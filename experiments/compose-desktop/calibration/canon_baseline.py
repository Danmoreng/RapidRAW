#!/usr/bin/env python3
"""Inventory local Canon references and measure four neutral Compose exports."""

import argparse
from array import array
from collections import Counter, defaultdict
from functools import cache
import hashlib
import json
from pathlib import Path
from statistics import mean, median
import subprocess
import sys


RAW = ".cr3"
JPEG = {".jpg", ".jpeg"}
MATCH_FIELDS = ("Model", "SerialNumber", "SubSecDateTimeOriginal")
EXPOSURE_FIELDS = ("ExposureTime", "FNumber", "ISO", "FocalLength", "Orientation")
TAGS = (
    *MATCH_FIELDS, *EXPOSURE_FIELDS, "DateTimeOriginal", "ImageUniqueID", "PictureStyle",
    "WhiteBalance", "ColorTempAsShot", "WBShiftAB", "WBShiftGM", "AutoLightingOptimizer",
    "HighlightTonePriority", "ColorSpace", "ProfileDescription", "ImageWidth", "ImageHeight",
    "LensType", "PeripheralIlluminationCorr", "DistortionCorrection",
    "ChromaticAberrationCorr", "DiffractionCorrection", "Contrast", "Saturation",
    "ColorTone", "Sharpness", "SharpnessFrequency", "SharpnessFineness", "SharpnessThreshold",
    "ExposureCompensation", "MeasuredEV", "DigitalLensOptimizer",
)
PROFILES = ("basic", "agx", "standard-v1", "neutral-v1")
FIT_STYLES = ("Standard", "Neutral", "Landscape")
KNOWN_STYLES = {"Auto", "Standard", "Neutral", "Portrait", "Landscape",
                "Faithful", "Monochrome", "Fine Detail"}
SOURCES = {"camera_jpeg", "camera_redevelopment", "embedded_camera_jpeg", "dpp"}
ROLES = {"comparison", "pilot", "train", "holdout"}
METRICS = ("mean_absolute_rgb_code_error", "oklab_euclidean_median", "oklab_euclidean_p95")


@cache
def digest(path):
    with open(path, "rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def write_json(path, data):
    with path.open("x", encoding="utf-8") as handle:
        json.dump(data, handle, indent=2, ensure_ascii=False, sort_keys=True)
        handle.write("\n")


def metadata(exiftool, paths):
    if not paths:
        return {}
    ordered = sorted(paths)
    # ExifTool's argument-file format accepts one unquoted argument per line.
    if any("\n" in str(path) or "\r" in str(path) for path in ordered):
        raise ValueError("File names containing line breaks cannot be passed to ExifTool")
    data = subprocess.check_output(
        [exiftool, "-j", *["-" + tag for tag in TAGS], "-@", "-"],
        input="".join(f"{path}\n" for path in ordered),
        text=True,
    )
    return {Path(item.pop("SourceFile")): item for item in json.loads(data)}


def capture_key(tags):
    values = tuple(tags.get(field) for field in MATCH_FIELDS)
    if all(values) and "." in values[-1]:
        return values
    return None


def compatible(raw, ref):
    return all(field in raw and field in ref and raw[field] == ref[field]
               for field in EXPOSURE_FIELDS)


def inventory(args):
    raw_dir = args.input.resolve()
    raw_paths = set(raw_dir.rglob("*" if args.recursive else "*.*"))
    raw_paths = {p.resolve() for p in raw_paths if p.is_file() and p.suffix.lower() == RAW}
    ref_dirs = {raw_dir, *(folder.resolve() for folder in args.reference_dir)}
    ref_paths = {
        p.resolve() for folder in ref_dirs for p in
        (folder.rglob("*") if args.recursive else folder.iterdir())
        if p.is_file() and p.suffix.lower() in JPEG
    }
    explicit = {}
    if args.mapping:
        mapping = args.mapping.resolve()
        for item in json.loads(mapping.read_text(encoding="utf-8")):
            raw = (mapping.parent / item["raw"]).resolve(strict=True)
            ref = (mapping.parent / item["reference"]).resolve(strict=True)
            if raw not in raw_paths or ref.suffix.lower() not in JPEG or ref in explicit:
                raise ValueError(f"Invalid or repeated explicit mapping: {raw} -> {ref}")
            if (item["source"] not in SOURCES or item["role"] not in ROLES
                    or not isinstance(item["scene"], str) or not item["scene"].strip()):
                raise ValueError(f"Invalid source, role or scene for {ref}")
            explicit[ref] = (raw, item)
            ref_paths.add(ref)
    tags = metadata(args.exiftool, raw_paths | ref_paths)
    by_capture = defaultdict(list)
    by_hash = defaultdict(list)
    raws = []
    for raw in sorted(raw_paths):
        raw_tags = tags.get(raw, {})
        record = {"path": str(raw), "sha256": digest(raw), "metadata": raw_tags}
        raws.append(record)
        by_hash[record["sha256"]].append(raw)
        key = capture_key(raw_tags)
        if key:
            by_capture[key].append(raw)

    pairs, excluded = [], []
    reference_data = {}
    for ref in sorted(ref_paths, key=lambda p: (p not in explicit, p)):
        ref_tags = tags.get(ref, {})
        record = {"path": str(ref), "sha256": digest(ref), "metadata": ref_tags}
        reference_data[ref] = record
        style = ref_tags.get("PictureStyle")
        raw, chosen = explicit.get(ref, (None, {}))
        key = capture_key(ref_tags)
        candidates = by_capture.get(key, [])
        if raw is not None:
            if raw not in candidates or not compatible(tags[raw], ref_tags):
                excluded.append({**record, "reason": "explicit_capture_metadata_mismatch"})
                continue
        else:
            matching = [p for p in candidates if compatible(tags[p], ref_tags)]
            if len({digest(p) for p in matching}) != 1:
                excluded.append({**record, "reason": (
                    "no_matching_capture" if not matching else "ambiguous_capture"
                ), "candidates": [str(p) for p in matching]})
                continue
            raw = next((p for p in matching if p.stem.casefold() == ref.stem.casefold()), matching[0])
        if style not in KNOWN_STYLES:
            excluded.append({**record, "reason": "missing_or_unknown_reference_picture_style"})
            continue
        if style == "Auto" and chosen.get("role") in {"train", "holdout"}:
            excluded.append({**record, "reason": "auto_is_not_a_fixed_picture_style"})
            continue
        source = chosen.get("source")
        if not source:
            source = "camera_jpeg" if raw.stem.casefold() == ref.stem.casefold() else "unconfirmed"
        pairs.append({
            "raw": str(raw), "raw_sha256": digest(raw), "reference": record,
            "capture": hashlib.sha256(json.dumps(key).encode()).hexdigest(),
            "source": source, "style": style, "role": chosen.get("role", "comparison"),
            "scene": chosen.get("scene"), "registration": "pending",
        })

    unique = []
    seen_refs = set()
    for pair in pairs:
        record = pair["reference"]
        key = (pair["raw_sha256"], record["sha256"])
        if key in seen_refs:
            excluded.append({**record, "reason": "duplicate_reference_bytes"})
            continue
        seen_refs.add(key)
        unique.append(pair)

    assigned = defaultdict(set)
    scene_roles = defaultdict(set)
    for pair in unique:
        if pair["role"] in {"train", "holdout"}:
            assigned[pair["capture"]].add(pair["scene"])
            scene_roles[pair["scene"]].add(pair["role"])
    if any(len(group) > 1 for group in assigned.values()) or any(
        len(roles) > 1 for roles in scene_roles.values()
    ):
        raise ValueError("A capture belongs to multiple scenes or a scene crosses train and holdout")

    manifest = {
        "schema": 1, "input": str(raw_dir), "exiftool_version": subprocess.check_output(
            [args.exiftool, "-ver"], text=True
        ).strip(), "raws": raws, "pairs": unique, "excluded": excluded,
        "duplicate_raw_paths": [list(map(str, group)) for group in by_hash.values() if len(group) > 1],
        "counts": {
            "raw": len(raw_paths), "jpeg": len(ref_paths),
            "raw_picture_styles": dict(Counter(r["metadata"].get("PictureStyle") or "unknown" for r in raws)),
            "jpeg_picture_styles": dict(Counter(r["metadata"].get("PictureStyle") or "unknown"
                                                for r in reference_data.values())),
            "paired_styles": dict(Counter(p["style"] for p in unique)),
            "excluded": dict(Counter(r["reason"] for r in excluded)),
        },
    }
    args.work.mkdir(parents=True, exist_ok=True, mode=0o700)
    write_json(args.work / "manifest.json", manifest)
    print(json.dumps(manifest["counts"], sort_keys=True))


def dimensions(ffprobe, path):
    result = subprocess.check_output([
        ffprobe, "-v", "error", "-select_streams", "v:0", "-show_entries",
        "stream=width,height", "-of", "csv=p=0", str(path),
    ], text=True)
    return tuple(map(int, result.strip().split(",")))


def pixels(ffmpeg, path, width, height):
    result = subprocess.check_output([
        ffmpeg, "-v", "error", "-threads", "2", "-filter_threads", "2", "-i", str(path),
        "-vf", f"scale={width}:{height}:flags=area", "-frames:v", "1", "-threads", "1",
        "-pix_fmt", "rgb48le", "-f", "rawvideo", "pipe:1",
    ])
    values = array("H", result)
    if sys.byteorder != "little":
        values.byteswap()
    if len(values) != width * height * 3:
        raise ValueError(f"Unexpected raster size: {path}")
    return values


def rgb_mae(first, second):
    return sum(abs(a - b) for a, b in zip(first, second, strict=True)) * 255 / (65535 * len(first))


def baseline(args):
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    if manifest["schema"] != 1:
        raise ValueError("Unsupported inventory schema")
    args.work.mkdir(parents=True, exist_ok=False, mode=0o700)
    selected = [r for r in manifest["raws"] if Path(r["path"]).name.casefold() in
                {name.casefold() for name in args.raw}]
    if len(selected) != len(set(name.casefold() for name in args.raw)):
        raise ValueError("Each --raw name must identify exactly one manifest entry")
    binary = args.renderer.resolve(strict=True)
    report = {"manifest_sha256": digest(args.manifest), "renderer_sha256": digest(binary), "raws": []}
    for item in selected:
        raw = Path(item["path"])
        if digest(raw) != item["sha256"]:
            raise ValueError(f"RAW changed after inventory: {raw}")
        results = {"raw": item, "exports": {}, "comparisons": []}
        samples = {}
        for profile in PROFILES:
            destination = args.work / f"{raw.stem}-{profile}.tiff"
            render = json.loads(subprocess.check_output(
                [str(binary), str(raw), str(destination), profile], text=True
            ))
            if not render["canon_profiles_applicable"]:
                raise ValueError(f"The renderer did not recognize this EOS R6 Mark III: {raw}")
            width, height = render["dimensions"]
            sample_size = (
                round(width * 576 / max(width, height)), round(height * 576 / max(width, height))
            )
            samples[profile] = pixels(args.ffmpeg, destination, *sample_size)
            results["exports"][profile] = {
                **render, "path": str(destination.resolve()), "sha256": digest(destination),
            }
        for pair in manifest["pairs"]:
            if pair["raw_sha256"] != item["sha256"]:
                continue
            ref = pair["reference"]
            path = Path(ref["path"])
            if digest(path) != ref["sha256"]:
                raise ValueError(f"Reference changed after inventory: {path}")
            if ref["metadata"].get("ColorSpace") != "sRGB" or ref["metadata"].get("ProfileDescription"):
                results["comparisons"].append({"reference": ref, "reason": "requires_icc_conversion"})
                continue
            ref_w, ref_h = dimensions(args.ffprobe, path)
            if ref["metadata"]["Orientation"] in {
                "Rotate 90 CW", "Rotate 270 CW", "Mirror horizontal and rotate 90 CW",
                "Mirror horizontal and rotate 270 CW",
            }:
                ref_w, ref_h = ref_h, ref_w
            if abs(ref_w / ref_h / (width / height) - 1) > 0.01:
                results["comparisons"].append({"reference": ref, "reason": "different_aspect_ratio"})
                continue
            ref_sample = pixels(args.ffmpeg, path, *sample_size)
            results["comparisons"].append({
                "reference": ref, "style": pair["style"], "sample_size": sample_size,
                "mean_absolute_rgb_code_error": {p: rgb_mae(ref_sample, a) for p, a in samples.items()},
                "registration": "orientation_and_dimensions_only",
            })
        report["raws"].append(results)
    write_json(args.work / "baseline.json", report)
    print(args.work / "baseline.json")


def fit(args):
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    baseline = json.loads(args.baselines.read_text(encoding="utf-8"))
    if manifest["schema"] != 1 or baseline["manifest_sha256"] != digest(args.manifest):
        raise ValueError("The baseline must come from this manifest")
    renders = {x["raw"]["sha256"]: x["exports"]["agx"] for x in baseline["raws"]}
    matcher = str(args.matcher.resolve(strict=True))
    renderer = args.renderer.resolve(strict=True)
    if baseline["renderer_sha256"] != digest(renderer):
        raise ValueError("The renderer binary has changed since the baseline")
    args.work.mkdir(parents=True, exist_ok=False, mode=0o700)
    mode = "exposure_diagnostic" if args.exposure_diagnostic else "neutral_controls"
    frames, outcomes = [], []
    for pair in manifest["pairs"]:
        if (pair["style"], pair["source"], pair["role"]) != (args.style, args.source, args.role):
            continue
        raw = Path(pair["raw"])
        ref = pair["reference"]
        target = Path(ref["path"])
        if digest(raw) != pair["raw_sha256"] or digest(target) != ref["sha256"]:
            raise ValueError(f"Input changed after inventory: {raw} / {target}")
        agx = renders.get(pair["raw_sha256"])
        if agx is None:
            outcomes.append({"pair": pair, "status": "baseline_missing"})
            continue
        source = Path(agx["path"])
        if digest(source) != agx["sha256"]:
            raise ValueError(f"Baseline TIFF changed: {source}")
        index = len(outcomes) + 1
        encoding = "srgb" if ref["metadata"].get("ColorSpace") == "sRGB" else "icc"

        def measure(image, name):
            path = args.work / f"{index}-{name}.json"
            subprocess.run([matcher, "pair", str(image), str(target), str(path), encoding], check=True)
            return path, json.loads(path.read_text())["report"]

        sample, neutral = measure(source, "neutral")
        outcome = {"pair": pair, "neutral": neutral, "status": neutral["status"]}
        outcomes.append(outcome)
        if neutral["status"] != "accepted":
            continue
        if args.exposure_diagnostic:
            offset = neutral["offset_ev_estimate"]
            if offset is None or not -5 <= offset <= 5:
                outcome["status"] = "invalid_exposure_estimate"
                continue
            destination = args.work / f"{index}-exposure-diagnostic.tiff"
            record = json.loads(subprocess.check_output(
                [str(renderer), str(raw), str(destination), "agx", str(offset)], text=True
            ))
            sample, adjusted = measure(destination, "exposure-diagnostic")
            outcome.update(diagnostic=adjusted, diagnostic_export=record, status=adjusted["status"])
            if adjusted["status"] != "accepted":
                continue
        frames.append({"scene": pair["scene"], "capture": pair["capture"], "sample": sample.name})

    write_json(args.work / "pairs.json", outcomes)
    if not frames:
        raise ValueError("No pairs accepted; see pairs.json")
    cameras = {o["pair"]["reference"]["metadata"]["Model"] for o in outcomes
               if o["status"] == "accepted"}
    if len(cameras) != 1:
        raise ValueError("A fit requires exactly one camera model")
    config = args.work / "fit-input.json"
    write_json(config, {
        "title": f"{next(iter(cameras))} {args.style} {mode}",
        "camera": next(iter(cameras)), "style": args.style, "source": args.source,
        "engine_revision": args.engine_revision, "mode": mode, "frames": frames,
    })
    subprocess.run([matcher, "fit", str(config), str(args.work / "fit.json"),
                    str(args.work / "candidate.cube")], check=True)
    print(args.work / "fit.json")


def evaluate(args):
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    baselines = json.loads(args.baselines.read_text(encoding="utf-8"))
    fitted = json.loads(args.fit.read_text(encoding="utf-8"))
    if manifest["schema"] != 1 or baselines["manifest_sha256"] != digest(args.manifest):
        raise ValueError("The baseline must come from this manifest")
    renderer = args.renderer.resolve(strict=True)
    if baselines["renderer_sha256"] != digest(renderer):
        raise ValueError("The renderer binary has changed since the baseline")
    if fitted["mode"] != "neutral_controls" or "cube_sha256" not in fitted:
        raise ValueError("Evaluation needs a grey-axis-approved fit at neutral controls")
    cube = args.fit.with_name("candidate.cube").resolve(strict=True)
    if digest(cube) != fitted["cube_sha256"]:
        raise ValueError("Candidate LUT has changed since fitting")
    matcher = str(args.matcher.resolve(strict=True))
    style = fitted["style"]
    reference_source = fitted["source"]
    rivals = ["basic", "agx"]
    if style in ("Standard", "Neutral"):
        rivals.append(style.lower() + "-v1")
    exports = {row["raw"]["sha256"]: row["exports"] for row in baselines["raws"]}
    training_captures = set(fitted["scenes"])
    training_scenes = set(fitted["scenes"].values())
    args.work.mkdir(parents=True, exist_ok=False, mode=0o700)
    outcomes = []
    by_scene = defaultdict(list)
    for pair in manifest["pairs"]:
        if (pair["style"], pair["source"], pair["role"]) != (style, reference_source, "holdout"):
            continue
        if pair["capture"] in training_captures or pair["scene"] in training_scenes:
            raise ValueError("A held-out capture or scene also occurs in training")
        ref = pair["reference"]
        if ref["metadata"]["Model"] != fitted["camera"]:
            raise ValueError("Held-out reference is from a different camera model")
        raw, target = Path(pair["raw"]), Path(ref["path"])
        if digest(raw) != pair["raw_sha256"] or digest(target) != ref["sha256"]:
            raise ValueError(f"Input changed after inventory: {raw} / {target}")
        profiles = exports.get(pair["raw_sha256"])
        outcome = {"pair": pair, "status": "baseline_missing"}
        outcomes.append(outcome)
        if profiles is None:
            continue
        if any(digest(Path(profiles[p]["path"])) != profiles[p]["sha256"] for p in rivals):
            raise ValueError(f"Baseline TIFF changed for {raw}")
        n = len(outcomes)
        encoding = "srgb" if ref["metadata"].get("ColorSpace") == "sRGB" else "icc"
        registration = args.work / f"{n}-registration.json"
        subprocess.run([matcher, "pair", profiles["agx"]["path"], str(target),
                        str(registration), encoding], check=True)
        registered = json.loads(registration.read_text())["report"]
        outcome.update(status=registered["status"], registration=registered)
        if registered["status"] == "registration_rejected":
            continue
        destination = args.work / f"{n}-candidate.tiff"
        exported = json.loads(subprocess.check_output(
            [str(renderer), str(raw), str(destination), "agx", "0", str(cube)], text=True
        ))
        outcome["candidate_renderer"] = exported
        metrics = {"agx": registered["aligned_metrics"]}
        for name, path in [(p, profiles[p]["path"]) for p in rivals if p != "agx"] + [
            ("greycard", str(destination))
        ]:
            result = args.work / f"{n}-{name}.json"
            subprocess.run([matcher, "measure", path, str(target), str(registration),
                            str(result), encoding], check=True)
            metrics[name] = json.loads(result.read_text())
        outcome.update(status="measured", metrics=metrics)
        by_scene[pair["scene"]].append(metrics)

    model_names = [*rivals, "greycard"]
    scene_metrics = {
        scene: {name: {key: mean(frame[name][key] for frame in rows) for key in METRICS}
                for name in model_names} for scene, rows in by_scene.items()
    }
    summary = {
        name: {key: median(scene[name][key] for scene in scene_metrics.values()) for key in METRICS}
        for name in model_names
    } if scene_metrics else {}
    compare_to = ["agx", *[p for p in rivals if p.endswith("-v1")]]
    comparisons = {
        name: {
            "improves_scene_median_oklab": summary["greycard"][METRICS[1]] < summary[name][METRICS[1]],
            "all_scene_p95_at_or_below_rival": all(s["greycard"][METRICS[2]] <= s[name][METRICS[2]]
                                                    for s in scene_metrics.values()),
        } for name in compare_to
    } if scene_metrics else {}
    write_json(args.work / "evaluation.json", {
        "style": style, "cube_sha256": fitted["cube_sha256"], "training_scenes": sorted(training_scenes),
        "holdout_scenes": scene_metrics, "scene_median": summary, "comparisons": comparisons,
        "frames": outcomes, "pipeline_stage": "display_srgb_creative_lut",
    })
    print(args.work / "evaluation.json")


def cross_validate(args):
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    baseline = json.loads(args.baselines.read_text(encoding="utf-8"))
    if manifest["schema"] != 1 or baseline["manifest_sha256"] != digest(args.manifest):
        raise ValueError("The baseline must come from this manifest")

    pairs = [pair for pair in manifest["pairs"]
             if pair["style"] == args.style and pair["source"] == args.source
             and pair["role"] in {"train", "holdout"}]
    scenes_by_capture = defaultdict(set)
    for pair in pairs:
        scenes_by_capture[pair["capture"]].add(pair["scene"])
    if any(len(scenes) != 1 for scenes in scenes_by_capture.values()):
        raise ValueError("A capture belongs to multiple scenes")
    scenes = sorted({pair["scene"] for pair in pairs})
    if len(scenes) < 3:
        raise ValueError("Cross-validation requires at least three assigned scenes")

    args.work.mkdir(parents=True, exist_ok=False, mode=0o700)
    results = []
    for index, scene in enumerate(scenes, start=1):
        fold = args.work / f"fold-{index:02d}"
        fold.mkdir()
        fold_manifest = fold / "manifest.json"
        fold_baseline = fold / "baseline.json"
        write_json(fold_manifest, {**manifest, "pairs": [
            {**pair, "role": "holdout" if pair["scene"] == scene else "train"} for pair in pairs
        ]})
        write_json(fold_baseline, {**baseline, "manifest_sha256": digest(fold_manifest)})

        inputs = dict(manifest=fold_manifest, baselines=fold_baseline,
                      renderer=args.renderer, matcher=args.matcher)
        fit(argparse.Namespace(**inputs, work=fold / "fit", style=args.style, source=args.source,
                               engine_revision=args.engine_revision, role="train", exposure_diagnostic=False))
        fit_path = fold / "fit" / "fit.json"
        fitted = json.loads(fit_path.read_text(encoding="utf-8"))
        trained = json.loads((fold / "fit" / "pairs.json").read_text(encoding="utf-8"))
        rejected_training = sum(row["status"] != "accepted" for row in trained)
        result = {"scene": scene, "folder": fold.name, "status": fitted["status"],
                  "rejected_training_pairs": rejected_training}
        if "cube_sha256" in fitted:
            evaluate(argparse.Namespace(**inputs, fit=fit_path, work=fold / "evaluation"))
            measured = json.loads((fold / "evaluation" / "evaluation.json").read_text(encoding="utf-8"))
            metrics = measured["holdout_scenes"].get(scene)
            status = "measured"
            if rejected_training:
                status = "incomplete_training"
            elif not metrics or any(row["status"] != "measured" for row in measured["frames"]):
                status = "incomplete_holdout"
            result.update(status=status, variant=fitted["variant"], metrics=metrics,
                          comparisons=measured["comparisons"])
        results.append(result)

    complete = [fold["metrics"] for fold in results if fold["status"] == "measured"]
    summary = {
        model: {key: median(scene[model][key] for scene in complete) for key in METRICS}
        for model in complete[0]
    } if complete else {}
    report = args.work / "cross-validation.json"
    write_json(report, {"style": args.style, "source": args.source, "folds": results,
                         "manifest_sha256": digest(args.manifest), "renderer_sha256": baseline["renderer_sha256"],
                         "complete_fold_count": len(complete), "scene_median": summary})
    print(report)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(required=True)
    scan = commands.add_parser("inventory")
    scan.add_argument("input", type=Path)
    scan.add_argument("work", type=Path)
    scan.add_argument("--reference-dir", action="append", type=Path, default=[])
    scan.add_argument("--mapping", type=Path)
    scan.add_argument("--recursive", action="store_true")
    scan.add_argument("--exiftool", default="exiftool")
    scan.set_defaults(run=inventory)
    render = commands.add_parser("baseline")
    render.add_argument("manifest", type=Path)
    render.add_argument("work", type=Path)
    render.add_argument("--renderer", required=True, type=Path)
    render.add_argument("--raw", required=True, action="append")
    render.add_argument("--ffmpeg", default="ffmpeg")
    render.add_argument("--ffprobe", default="ffprobe")
    render.set_defaults(run=baseline)
    match = commands.add_parser("fit")
    match.add_argument("manifest", type=Path)
    match.add_argument("baselines", type=Path)
    match.add_argument("work", type=Path)
    match.add_argument("--renderer", required=True, type=Path)
    match.add_argument("--matcher", required=True, type=Path)
    match.add_argument("--engine-revision", required=True)
    match.add_argument("--style", choices=FIT_STYLES, required=True)
    match.add_argument("--source", choices=sorted(SOURCES), required=True)
    match.add_argument("--role", choices=("pilot", "train"), required=True)
    match.add_argument("--exposure-diagnostic", action="store_true")
    match.set_defaults(run=fit)
    holdout = commands.add_parser("evaluate")
    holdout.add_argument("manifest", type=Path)
    holdout.add_argument("baselines", type=Path)
    holdout.add_argument("fit", type=Path)
    holdout.add_argument("work", type=Path)
    holdout.add_argument("--renderer", required=True, type=Path)
    holdout.add_argument("--matcher", required=True, type=Path)
    holdout.set_defaults(run=evaluate)
    validation = commands.add_parser("cross-validate", help="Fit and test once for each held-out scene")
    validation.add_argument("manifest", type=Path)
    validation.add_argument("baselines", type=Path)
    validation.add_argument("work", type=Path)
    validation.add_argument("--renderer", required=True, type=Path)
    validation.add_argument("--matcher", required=True, type=Path)
    validation.add_argument("--engine-revision", required=True)
    validation.add_argument("--style", choices=FIT_STYLES, required=True)
    validation.add_argument("--source", choices=sorted(SOURCES), required=True)
    validation.set_defaults(run=cross_validate)
    args = cli.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
