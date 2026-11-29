# Canon reference calibration

The tools work with local files and leave the originals and sidecars untouched. The renderer uses the Compose TIFF exporter with a fresh recipe, the camera's as-shot white balance, and lens corrections off. It records the adapter, recipe and dimensions for each export.

## Build

From the Compose experiment directory, use Rust 1.98 and a Vulkan adapter. The inventory and comparison commands also need Python 3.11 or newer, ExifTool, FFmpeg and ffprobe.

```sh
cargo build --manifest-path native/Cargo.toml --locked --features calibration --examples
cargo build --manifest-path calibration/matcher/Cargo.toml --locked --release
renderer="$PWD/native/target/debug/examples/calibration-render"
matcher="$PWD/calibration/matcher/target/release/compose-greycard-match"
```

The separately locked matcher uses Greycard commit `59c282616d22bace4b169adff62fa6d7dd7cee92`. Its dependency tree includes Greycard's pinned Rawler fork. The Compose renderer and its Rawler dependency build independently.

## Inventory, render and fit

The optional mapping is a JSON array. Paths are relative to the mapping file or absolute. Each explicit entry still has to match the camera model, serial number, capture timestamp with subseconds, exposure settings and orientation. Use the same scene for burst frames, duplicate captures and adjacent views of the same subject. Give every scene one role.

```json
[
  {
    "raw": "raws/frame.CR3",
    "reference": "camera/frame-standard.JPG",
    "source": "camera_redevelopment",
    "scene": "example-scene",
    "role": "train"
  }
]
```

Use `train` and `holdout` for independent scenes, or `pilot` for a one-scene fit. Auto JPEGs can serve as comparisons. The manifest takes Picture Style from the reference JPEG, including Standard, Neutral and Landscape.

```sh
python3 calibration/canon_baseline.py inventory /path/to/raws /private/run/inventory \
  --mapping /private/run/references.json
python3 calibration/canon_baseline.py baseline /private/run/inventory/manifest.json /private/run/baseline \
  --renderer "$renderer" --raw frame.CR3 --raw other-frame.CR3
python3 calibration/canon_baseline.py fit /private/run/inventory/manifest.json /private/run/baseline/baseline.json \
  /private/run/standard --renderer "$renderer" --matcher "$matcher" \
  --engine-revision "$(git rev-parse HEAD)" --style Standard --source camera_redevelopment --role train
python3 calibration/canon_baseline.py evaluate /private/run/inventory/manifest.json /private/run/baseline/baseline.json \
  /private/run/standard/fit.json /private/run/standard-holdout --renderer "$renderer" --matcher "$matcher"
```

The fitter registers each pair and samples flat, unclipped blocks with equal total weight per scene. It tries Greycard's full model, then the matrix and curves, then the matrix alone, in that order. The first result that passes Greycard's original grey-axis guard can be written as a candidate. If the grey-axis check fails for all three variants, the run writes its report without a LUT. Specify `--exposure-diagnostic` in a fresh fit directory to rerender using an exposure estimate from each target JPEG and inspect the effect separately.

Holdout evaluation uses the AgX registration for all renderings of a capture. It records mean absolute RGB error in eight-bit sRGB code values and median and 95th percentile Euclidean Oklab distances on the 0–1 lightness scale. The candidate uses the existing Compose **Display sRGB** LUT import at 100%. The tool reports results for a private candidate and assigns no built-in camera profile ID.

Use `cross-validate` to repeat the comparison with each assigned scene held out in turn. Each run refits the other scenes using the same neutral controls and grey-axis guard. Captures from the same scene stay together. The report lists all folds and computes medians over complete folds. Check `complete_fold_count` before comparing those medians across styles. The command reuses the existing baseline TIFFs and writes one candidate TIFF per measured holdout capture, so allow disk space for those renders.

```sh
python3 calibration/canon_baseline.py cross-validate /private/run/inventory/manifest.json /private/run/baseline/baseline.json \
  /private/run/standard-cross-validation --renderer "$renderer" --matcher "$matcher" \
  --engine-revision "$(git rev-parse HEAD)" --style Standard --source camera_redevelopment
```

```sh
python3 calibration/verify_display_lut.py "$renderer" /private/run/lut-validation /private/run/standard/candidate.cube
"$renderer" /path/to/frame.CR3 /private/run/profile-input.tiff agx-profile-input
```

## Scopes

The headless sampler emits waveform, RGB parade and vectorscope PNGs and a JSON report. It samples the developed, cropped image before the monitor transform, with a longest edge of at most 256 pixels. For a single scope specify `channel` as `rgb`, `luma`, `parade` or `vectorscope` in the optional configuration.

```sh
native/target/debug/examples/calibration-scopes /path/to/frame.CR3 /private/run/scopes
native/target/debug/examples/calibration-scopes /path/to/frame.CR3 /private/run/mask-scopes /private/run/scope-recipe.json
```

The configuration accepts an `edit` object and a `work` object with the existing native mask and healing format. The optional zero-based `mask_index` selects a mask in that same recipe snapshot. Disabled masks carry zero weight. Active masks use their effective coverage including inversion and opacity. Provide `lut_directory` for a recipe that references a saved LUT. The JSON report includes sample size, bytes read back, validity and effective coverage, bin totals before display normalization, and processing times.

The Compose viewport exposes a live result through `NativeViewport.selectScope`. It uses the active Vulkan preview and samples before the monitor transform and editing overlays. Each request chooses one of the same four scopes. It may also choose the selected mask in the editor. Requests coalesce during interaction, and the viewport discards a result if a newer request has replaced it.

Set `RAPIDRAW_COMPOSE_SCOPE_PROBE` to `rgb`, `luma`, `parade` or `vectorscope` when starting Compose to log accepted sample sizes, coverage and result hashes. Add `:mask` to sample the selected editor mask. Without a scope consumer or a probe, the viewport does not submit scope sampling work.
