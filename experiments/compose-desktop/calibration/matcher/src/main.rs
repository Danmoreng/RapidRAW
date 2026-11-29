// SPDX-License-Identifier: GPL-3.0-or-later
use std::collections::BTreeMap;
use std::fs::File;
use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};

use anyhow::{Context, Result, bail, ensure};
use greycard_match::{
    FIT_VERSION, Model, Picture,
    color::{decode3, delta_e},
    cube::{FITTED, cube_text},
    exposure::offset_stops,
    fit::LutParams,
    grey::GreyAxis,
    pairs::pairs,
    register::{NCC_MIN, register},
};
use image::{DynamicImage, ImageDecoder, ImageReader, Rgb32FImage, imageops::FilterType};
use moxcms::{ColorProfile, Layout, TransformOptions};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const DONOR: &str = "59c282616d22bace4b169adff62fa6d7dd7cee92";
const EDGE: u32 = 2048;
const MIN_BLOCKS: usize = 32;

#[derive(Debug, Serialize, Deserialize)]
struct Block {
    render: [f32; 3],
    jpeg: [f32; 3],
}

#[derive(Serialize, Deserialize)]
struct Sample {
    report: Value,
    blocks: Vec<Block>,
}

#[derive(Deserialize)]
struct FitInput {
    title: String,
    camera: String,
    style: String,
    source: String,
    mode: String,
    engine_revision: String,
    frames: Vec<Frame>,
}

#[derive(Deserialize)]
struct Frame {
    scene: String,
    capture: String,
    sample: PathBuf,
}

fn load_picture(path: &Path, assume_srgb: bool) -> Result<Picture> {
    let mut decoder = ImageReader::open(path)?
        .with_guessed_format()?
        .into_decoder()?;
    let orientation = decoder.orientation()?;
    let profile = decoder.icc_profile()?;
    let mut image = DynamicImage::from_decoder(decoder)?;
    image.apply_orientation(orientation);
    let mut rgb = image.into_rgb32f();
    if let Some(bytes) = profile {
        let source = ColorProfile::new_from_slice(&bytes)?;
        let convert = source.create_transform_f32(
            Layout::Rgb,
            &ColorProfile::new_srgb(),
            Layout::Rgb,
            TransformOptions::default(),
        )?;
        let mut encoded = vec![0.0; rgb.as_raw().len()];
        convert.transform(rgb.as_raw(), &mut encoded)?;
        rgb = Rgb32FImage::from_raw(rgb.width(), rgb.height(), encoded)
            .context("Invalid RGB conversion output")?;
    } else {
        ensure!(
            assume_srgb,
            "Input has no ICC profile and sRGB was not established"
        );
    }
    let (w, h) = rgb.dimensions();
    if w.max(h) > EDGE {
        let scale = EDGE as f64 / f64::from(w.max(h));
        let side = |v| (f64::from(v) * scale).round().max(1.0) as u32;
        rgb = image::imageops::resize(&rgb, side(w), side(h), FilterType::Triangle);
    }
    let (w, h) = rgb.dimensions();
    let data = rgb
        .into_raw()
        .as_chunks::<3>()
        .0
        .iter()
        .map(|pixel| pixel.map(|v| v.clamp(0.0, 1.0)))
        .collect();
    Ok(Picture::new(w as usize, h as usize, data))
}

fn sample(render_path: &Path, jpeg_path: &Path, assume_srgb: bool) -> Result<Sample> {
    let render = load_picture(render_path, false)?;
    let jpeg = load_picture(jpeg_path, assume_srgb)?;
    Ok(compare(render, jpeg))
}

fn compare(render: Picture, jpeg: Picture) -> Sample {
    let reg = register(&render, &jpeg);
    let (w, h) = (render.width, render.height);
    let mut report = json!({
        "scale": reg.scale, "dx": reg.dx, "dy": reg.dy, "ncc": reg.ncc,
        "minimum_ncc": NCC_MIN, "dimensions": [w, h],
        "reference_dimensions": [jpeg.width, jpeg.height],
        "minimum_blocks": MIN_BLOCKS,
    });
    if !reg.ncc.is_finite() || reg.ncc < NCC_MIN {
        report["status"] = json!("registration_rejected");
        return Sample {
            report,
            blocks: vec![],
        };
    }
    let aligned = jpeg.warp_to(w, h, reg.scale, reg.dy, reg.dx);
    let coverage = jpeg.coverage(w, h, reg.scale, reg.dy, reg.dx);
    let samples = pairs(&render, &aligned, &coverage);
    let count = samples.pairs.len();
    report["coverage"] = json!(coverage.data.iter().sum::<f32>() / (w * h) as f32);
    report["accepted_blocks"] = json!(count);
    report["total_blocks"] = json!(samples.total);
    report["offset_ev_estimate"] = json!(offset_stops(&samples));
    report["aligned_metrics"] = metrics(
        render
            .data
            .iter()
            .zip(&aligned.data)
            .zip(&coverage.data)
            .filter(|(_, valid)| **valid > 0.0)
            .map(|(pair, _)| pair),
    );
    report["status"] = json!(if count < MIN_BLOCKS {
        "too_few_blocks"
    } else {
        "accepted"
    });
    let blocks = samples
        .pairs
        .into_iter()
        .map(|p| Block {
            render: p.render,
            jpeg: p.jpeg,
        })
        .collect();
    Sample { report, blocks }
}

fn measure_registered(render: Picture, jpeg: Picture, sample: Sample) -> Result<Value> {
    let report = sample.report;
    ensure!(
        matches!(
            report["status"].as_str(),
            Some("accepted" | "too_few_blocks")
        ),
        "Reference registration did not pass"
    );
    let [w, h] = [render.width, render.height];
    ensure!(
        report["dimensions"] == json!([w, h])
            && report["reference_dimensions"] == json!([jpeg.width, jpeg.height]),
        "Image geometry differs from the saved registration"
    );
    let number = |key: &str| {
        report[key]
            .as_f64()
            .map(|v| v as f32)
            .with_context(|| format!("Missing registration field: {key}"))
    };
    let (scale, dy, dx) = (number("scale")?, number("dy")?, number("dx")?);
    let aligned = jpeg.warp_to(w, h, scale, dy, dx);
    let coverage = jpeg.coverage(w, h, scale, dy, dx);
    Ok(metrics(
        render
            .data
            .iter()
            .zip(&aligned.data)
            .zip(&coverage.data)
            .filter(|(_, valid)| **valid > 0.0)
            .map(|(pair, _)| pair),
    ))
}

fn metrics<'a>(pairs: impl Iterator<Item = (&'a [f32; 3], &'a [f32; 3])>) -> Value {
    let mut distance = Vec::new();
    let mut rgb = 0.0;
    for (&a, &b) in pairs {
        distance.push(delta_e(decode3(a), decode3(b)));
        rgb += a
            .into_iter()
            .zip(b)
            .map(|(a, b)| f64::from((a - b).abs()))
            .sum::<f64>();
    }
    if distance.is_empty() {
        return Value::Null;
    }
    distance.sort_unstable_by(f32::total_cmp);
    let percentile = |p: f64| distance[((distance.len() - 1) as f64 * p).round() as usize];
    json!({
        "count": distance.len(),
        "mean_absolute_rgb_code_error": rgb * 255.0 / (distance.len() * 3) as f64,
        "oklab_euclidean_median": percentile(0.50_f64),
        "oklab_euclidean_p95": percentile(0.95_f64),
    })
}

fn create(path: &Path) -> Result<File> {
    Ok(File::options().write(true).create_new(true).open(path)?)
}

fn write_json(path: &Path, value: &impl Serialize) -> Result<()> {
    let mut file = BufWriter::new(create(path)?);
    serde_json::to_writer_pretty(&mut file, value)?;
    writeln!(file)?;
    file.flush()?;
    Ok(())
}

fn grey_report(grey: GreyAxis) -> Value {
    json!({ "passed": grey.holds(), "cast": grey.cast, "drift": grey.drift,
        "fall": grey.fall, "fall_at": grey.fall_at })
}

fn guarded_fit(x: &[[f32; 3]], y: &[[f32; 3]]) -> (Model, &'static str, Vec<Value>) {
    let mut model = Model::fit(x, y, LutParams::default());
    let mut attempts = Vec::new();
    for variant in ["full", "matrix_and_curves", "matrix"] {
        match variant {
            "matrix_and_curves" => model.lattice = None,
            "matrix" => model.curves = None,
            _ => (),
        }
        let grey = model.grey_axis();
        attempts.push(json!({ "variant": variant, "grey_axis": grey_report(grey) }));
        if grey.holds() {
            return (model, variant, attempts);
        }
    }
    (model, "rejected", attempts)
}

fn fit(config: &Path, report: &Path, cube: &Path) -> Result<()> {
    ensure!(
        !report.exists() && !cube.exists() && report != cube,
        "Use fresh output paths"
    );
    let input: FitInput = serde_json::from_reader(File::open(config)?)?;
    ensure!(
        matches!(input.style.as_str(), "Standard" | "Neutral" | "Landscape")
            && matches!(
                input.mode.as_str(),
                "neutral_controls" | "exposure_diagnostic"
            ),
        "A fit needs a supported fixed style and exposure mode"
    );
    let mut captures = BTreeMap::new();
    let mut scenes: BTreeMap<&str, Vec<Block>> = BTreeMap::new();
    for frame in &input.frames {
        ensure!(
            !frame.scene.is_empty()
                && !frame.capture.is_empty()
                && captures.insert(&frame.capture, &frame.scene).is_none(),
            "Missing scene/capture or a repeated capture"
        );
        let path = config
            .parent()
            .unwrap_or(Path::new("."))
            .join(&frame.sample);
        let sample: Sample = serde_json::from_reader(File::open(&path)?)?;
        ensure!(
            sample.report["status"] == "accepted" && sample.blocks.len() >= MIN_BLOCKS,
            "Pair was not accepted: {}",
            path.display()
        );
        ensure!(
            sample.blocks.iter().all(|b| b
                .render
                .iter()
                .chain(&b.jpeg)
                .all(|v| (0.0..=1.0).contains(v))),
            "Invalid encoded sRGB data"
        );
        scenes
            .entry(&frame.scene)
            .or_default()
            .extend(sample.blocks);
    }
    let per_scene = scenes
        .values()
        .map(Vec::len)
        .min()
        .context("No training scenes")?;
    let (x, y): (Vec<_>, Vec<_>) = scenes
        .values()
        .flat_map(|blocks| {
            (0..per_scene).map(move |i| {
                let b = &blocks[i * blocks.len() / per_scene];
                (b.render, b.jpeg)
            })
        })
        .unzip();
    let (model, variant, attempts) = guarded_fit(&x, &y);
    let grey = model.grey_axis();
    let fitted: Vec<_> = x.iter().map(|&value| model.apply(value)).collect();
    let mut result = json!({
        "status": if grey.holds() { "candidate_pending_holdout" } else { "grey_axis_rejected" },
        "engine_revision": input.engine_revision,
        "matcher_revision": DONOR, "greycard_fit_version": FIT_VERSION,
        "camera": input.camera, "style": input.style, "source": input.source, "mode": input.mode,
        "transfer": "encoded_sRGB", "pipeline_stage": "after_neutral_AgX_export",
        "variant": variant, "grey_axis_attempts": attempts,
        "lens_corrections": "off",
        "scenes": captures, "training_blocks_per_scene": per_scene,
        "training_baseline": metrics(x.iter().zip(&y)),
        "training_fitted": metrics(fitted.iter().zip(&y)),
        "grey_axis": grey_report(grey),
    });
    if grey.holds() {
        let fit = FIT_VERSION.to_string();
        let table = cube_text(
            &model,
            &input.title,
            &[
                ("display_curve", "agx"),
                ("fit", &fit),
                ("reference_source", &input.source),
                ("greycard_revision", DONOR),
                ("exposure_mode", &input.mode),
                ("model_variant", variant),
            ],
        )
        .replacen(
            FITTED,
            "fitted from paired sRGB exports by greycard-match",
            1,
        );
        create(cube)?.write_all(table.as_bytes())?;
        result["cube_sha256"] = json!(format!("{:x}", Sha256::digest(table.as_bytes())));
    }
    write_json(report, &result)
}

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    match args.as_slice() {
        [cmd, render, target, report, encoding] if cmd == "pair" => {
            ensure!(
                matches!(encoding.to_str(), Some("srgb" | "icc")),
                "Expected srgb or icc"
            );
            let result = sample(Path::new(render), Path::new(target), encoding == "srgb")?;
            write_json(Path::new(report), &result)
        }
        [cmd, config, report, cube] if cmd == "fit" => {
            fit(Path::new(config), Path::new(report), Path::new(cube))
        }
        [cmd, render, target, registered, report, encoding] if cmd == "measure" => {
            ensure!(
                matches!(encoding.to_str(), Some("srgb" | "icc")),
                "Expected srgb or icc"
            );
            let rendered = load_picture(Path::new(render), false)?;
            let jpeg = load_picture(Path::new(target), encoding == "srgb")?;
            let registration = serde_json::from_reader(File::open(registered)?)?;
            write_json(
                Path::new(report),
                &measure_registered(rendered, jpeg, registration)?,
            )
        }
        _ => bail!(
            "usage: compose-greycard-match pair RENDER REFERENCE REPORT srgb|icc\n       compose-greycard-match fit CONFIG REPORT OUT.cube\n       compose-greycard-match measure RENDER REFERENCE REGISTRATION REPORT srgb|icc"
        ),
    }
}
