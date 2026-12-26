use std::{
    fs::{self, File},
    path::{Path, PathBuf},
    sync::Arc,
};

use anyhow::{Result, bail, ensure};
use serde_json::{Value, json};

use crate::denoise::DenoiseMethod;
use crate::export::{FileFormat, Options, export};
use crate::export_metadata::{ExportMetadata, is_cr3};
use crate::lens::{ALL, CHROMATIC_ABERRATION, DISTORTION};
use crate::lut::LutStore;
use crate::masks::{LocalWork, parse_work};
use crate::raw::{RawOptions, develop_file};
use crate::recipe::{Edit, RawProfile};
use crate::render::color_space::OutputColorSpace;
use crate::scope_capture::{Request, capture_path};

/// Capture the complete oriented RAW field at one of the optics measurement stages.
pub fn optics(source: &Path, output: &Path, stage: &str, corrections: &str) -> Result<Value> {
    ensure!(is_cr3(source), "Optics calibration expects a CR3 sensor source.");
    let lens_corrections = match corrections {
        "off" => 0,
        "ca" => CHROMATIC_ABERRATION,
        "distortion" => DISTORTION,
        "ca-distortion" => CHROMATIC_ABERRATION | DISTORTION,
        "all" => ALL,
        _ => bail!("Unknown lens correction selection: {corrections}"),
    };
    if stage == "developed" {
        ensure!(matches!(corrections, "off" | "ca"), "Only early Lensfun CA is available during development.");
        ensure!(!output.exists(), "The output file already exists.");
        let parent = output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(Path::new("."));
        let mut file = tempfile::NamedTempFile::new_in(parent)?;
        let (image, color, lens) = develop_file(source, None, RawOptions {
            lens_ca: corrections == "ca", match_camera: false,
        })?;
        let (width, height) = image.dimensions();
        tiff::encoder::TiffEncoder::new(file.as_file_mut())?
            .write_image::<tiff::encoder::colortype::RGB32Float>(width, height, image.as_raw())?;
        file.persist_noclobber(output)?;
        return Ok(json!({
            "source_kind": "decoded_raw",
            "stage": stage,
            "dimensions": [width, height],
            "lens": lens.name.to_string_lossy(),
            "focal_mm": lens.focal,
            "lens_tca_applied_during_development": color.lens_tca_applied,
            "color_space": "linear Rec.2020",
        }));
    }

    let format = match stage {
        "geometry" => FileFormat::GeometryTiff,
        "export" => FileFormat::Tiff,
        _ => bail!("Unknown optics capture stage: {stage}"),
    };
    let report = export(
        source,
        output,
        Edit { lens_corrections, ..Edit::default() },
        Options {
            format,
            color_space: OutputColorSpace::Srgb,
            longest_edge: 0,
            jpeg_quality: 94,
            metadata: ExportMetadata::None,
            denoise: DenoiseMethod::Off,
            prefer_gpu: None,
            entry_point: "export_main",
        },
        LocalWork::default(),
        None,
        None,
    )?;
    Ok(json!({
        "source_kind": "decoded_raw",
        "stage": stage,
        "corrections": corrections,
        "dimensions": report.dimensions,
        "lens_tca_applied_during_development": report.source_color.is_some_and(|c| c.lens_tca_applied),
        "color_space": if stage == "geometry" { "linear Rec.2020" } else { "sRGB" },
        "adapter": report.adapter.name,
        "driver": report.adapter.driver_info,
    }))
}

/// Develop a CR3 through the same TIFF exporter as the editor.
pub fn render(
    source: &Path,
    output: &Path,
    profile: &str,
    exposure: f32,
    lut: Option<&Path>,
) -> Result<Value> {
    let raw = is_cr3(source);
    ensure!(
        raw || lut.is_some() || profile == "basic",
        "Calibration expects a CR3 sensor source."
    );
    ensure!(
        raw || matches!(profile, "basic" | "agx"),
        "Camera profiles require a CR3 source."
    );
    let profile_input = profile == "agx-profile-input";
    ensure!(
        !profile_input || lut.is_none(),
        "The profile input capture has no creative LUT."
    );
    ensure!(
        exposure.is_finite() && (-5.0..=5.0).contains(&exposure),
        "Invalid exposure offset."
    );
    let (agx, raw_profile) = match profile {
        "basic" => (false, None),
        "match-camera" => (false, Some(RawProfile::MatchCamera)),
        "match-camera-agx" => (true, Some(RawProfile::MatchCamera)),
        "agx" | "agx-profile-input" => (true, None),
        "standard-v1" => (true, Some(RawProfile::Standard)),
        "neutral-v1" => (true, Some(RawProfile::Neutral)),
        _ => bail!("Unknown calibration profile: {profile}"),
    };
    let mut edit = Edit {
        exposure,
        agx,
        raw_profile,
        ..Edit::default()
    };
    let isolated_store = lut.map(|_| tempfile::tempdir()).transpose()?;
    let luts = if let Some((path, directory)) = lut.zip(isolated_store.as_ref()) {
        let store = Arc::new(LutStore::new(directory.path().to_path_buf()));
        edit.lut.asset = Some(store.import(path)?);
        Some(store)
    } else {
        None
    };
    let report = export(
        source,
        output,
        edit,
        Options {
            format: FileFormat::Tiff,
            color_space: OutputColorSpace::Srgb,
            longest_edge: 0,
            jpeg_quality: 94,
            metadata: ExportMetadata::None,
            denoise: DenoiseMethod::Off,
            prefer_gpu: None,
            entry_point: if profile_input {
                "profile_input_main"
            } else {
                "export_main"
            },
        },
        LocalWork::default(),
        None,
        luts,
    )?;
    let color = report.source_color;
    Ok(json!({
        "source_kind": if color.is_some() { "decoded_raw" } else { "raster" },
        "profile": profile,
        "recipe": edit,
        "recipe_wire": edit.values().as_slice(),
        "white_balance": color.map(|color| json!({
            "mode": "as_shot",
            "temperature": color.white_balance.temperature,
            "tint": color.white_balance.tint,
        })),
        "baseline_ev": color.map(|color| color.baseline),
        "effective_baseline_ev": color.map(|color| color.baseline_for(&edit)),
        "camera_match": color.and_then(|color| color.camera_match),
        "canon_profiles_applicable": color.is_some_and(|color| color.canon_r6m3),
        "lut_stage": lut.map(|_| "display_srgb_creative_lut"),
        "profile_input": profile_input,
        "dimensions": report.dimensions,
        "adapter": {
            "name": report.adapter.name,
            "device_type": format!("{:?}", report.adapter.device_type),
            "backend": format!("{:?}", report.adapter.backend),
            "driver": report.adapter.driver,
            "driver_info": report.adapter.driver_info,
        },
        "output_color_space": "sRGB",
        "output_format": "TIFF RGB16",
    }))
}

#[derive(Default, serde::Deserialize)]
#[serde(default, deny_unknown_fields)]
struct ScopeOptions {
    edit: Edit,
    work: Value,
    mask_index: Option<usize>,
    channel: Option<String>,
    lut_directory: Option<PathBuf>,
}

/// Measure developed SDR pixels across the cropped image before monitor ICC and overlays.
pub fn scopes(source: &Path, output: &Path, config: Option<&Path>) -> Result<Value> {
    let options: ScopeOptions = match config {
        Some(path) => serde_json::from_reader(File::open(path)?)?,
        None => ScopeOptions::default(),
    };
    let edit = Edit::from_values(options.edit.values())?;
    let work = if options.work.is_null() {
        LocalWork::default()
    } else {
        parse_work(&options.work.to_string())?
    };
    let channel = options.channel.as_deref();
    ensure!(
        matches!(
            channel,
            None | Some("rgb" | "luma" | "parade" | "vectorscope")
        ),
        "Unknown scope channel."
    );
    fs::create_dir(output)?;
    let result = capture_path(
        source,
        Request {
            edit,
            work,
            mask_index: options.mask_index,
            channel,
            luts: options
                .lut_directory
                .map(|path| Arc::new(LutStore::new(path))),
            generation: None,
        },
    )?;
    let planes = result.analysis.planes;
    for (name, values) in [
        ("waveform-rgb", &planes.rgb),
        ("waveform-luma", &planes.luma),
        ("parade", &planes.parade),
        ("vectorscope", &planes.vectorscope),
    ] {
        if !values.is_empty() {
            image::save_buffer(
                output.join(format!("{name}.png")),
                values,
                planes.width,
                planes.height,
                image::ColorType::Rgba8,
            )?;
        }
    }
    let [red, green, blue, luma, parade, vectorscope] = result.analysis.counts;
    let report = json!({
        "source_kind": if result.decoded_raw { "decoded_raw" } else { "raster" },
        "source_size": result.source_size,
        "sample_size": result.sample_size,
        "mask_index": options.mask_index,
        "valid_pixels": result.valid_pixels,
        "effective_coverage": result.effective_coverage,
        "unscaled_bin_totals": { "red": red, "green": green, "blue": blue,
            "luma": luma, "parade": parade, "vectorscope": vectorscope },
        "channel": channel,
        "readback_bytes": result.readback_bytes,
        "gpu_readback_ms": result.gpu_readback_ms,
        "cpu_scopes_ms": result.cpu_scopes_ms,
        "adapter": result.adapter.name,
        "driver": result.adapter.driver_info,
        "color_space": "SDR sRGB before monitor ICC",
    });
    serde_json::to_writer_pretty(File::create(output.join("scopes.json"))?, &report)?;
    Ok(report)
}
