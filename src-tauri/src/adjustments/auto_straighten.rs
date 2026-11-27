use super::straighten_detection::{ANALYSIS_MAX_DIM, detect_rotation};
use crate::app::state::AppState;
use crate::decode::formats::is_raw_file;
use crate::masks::generation::build_full_warped_image;
use crate::render::adjustment_utils::apply_orientation_and_flip;
use crate::render::geometry::Crop;
use crate::render::image_processing::downscale_f32_image;
use image::DynamicImage;
use serde_json::{Value, json};

fn rotation_for_image(
    image: &DynamicImage,
    path: &str,
    is_raw: bool,
    adjustments: &Value,
) -> Option<f64> {
    let proxy = downscale_f32_image(image, ANALYSIS_MAX_DIM, ANALYSIS_MAX_DIM);
    let warped = build_full_warped_image(&proxy, is_raw, path, adjustments);
    let oriented = apply_orientation_and_flip(warped, adjustments);
    detect_rotation(&oriented.to_luma8())
}

fn crop_within_bounds(crop: &Crop, width: f64, height: f64, rotation: f64) -> bool {
    let (sin, cos) = (-rotation).to_radians().sin_cos();
    let (cx, cy) = (width / 2.0, height / 2.0);
    [
        (crop.x, crop.y),
        (crop.x + crop.width, crop.y),
        (crop.x, crop.y + crop.height),
        (crop.x + crop.width, crop.y + crop.height),
    ]
    .iter()
    .all(|&(x, y)| {
        let rx = cos * (x - cx) - sin * (y - cy) + cx;
        let ry = sin * (x - cx) + cos * (y - cy) + cy;
        (-1.0..=width + 1.0).contains(&rx) && (-1.0..=height + 1.0).contains(&ry)
    })
}

fn centered_crop(width: f64, height: f64, aspect_ratio: f64, rotation: f64) -> Crop {
    let (sin, cos) = (rotation.abs() % 180.0).to_radians().sin_cos();
    let crop_height = (height / (aspect_ratio * sin + cos)).min(width / (aspect_ratio * cos + sin));
    let crop_width = aspect_ratio * crop_height;
    Crop {
        x: ((width - crop_width) / 2.0).round(),
        y: ((height - crop_height) / 2.0).round(),
        width: crop_width.round(),
        height: crop_height.round(),
    }
}

fn crop_for_rotation(
    width: f64,
    height: f64,
    aspect_ratio: Option<f64>,
    rotation: f64,
    current: Option<Crop>,
    rotation_delta: f64,
) -> Crop {
    let aspect_ratio = aspect_ratio
        .filter(|ratio| *ratio > 0.0)
        .unwrap_or(width / height);
    let Some(current) = current else {
        return centered_crop(width, height, aspect_ratio, rotation);
    };

    let (sin, cos) = rotation_delta.to_radians().sin_cos();
    let (px, py) = (
        current.x + current.width / 2.0 - width / 2.0,
        current.y + current.height / 2.0 - height / 2.0,
    );
    let followed = Crop {
        x: (width / 2.0 + px * cos - py * sin - current.width / 2.0).round(),
        y: (height / 2.0 + px * sin + py * cos - current.height / 2.0).round(),
        ..current
    };
    if crop_within_bounds(&followed, width, height, rotation) {
        return followed;
    }

    let (center_x, center_y) = (
        followed.x + followed.width / 2.0,
        followed.y + followed.height / 2.0,
    );
    let scaled = |scale: f64| Crop {
        x: center_x - followed.width * scale / 2.0,
        y: center_y - followed.height * scale / 2.0,
        width: followed.width * scale,
        height: followed.height * scale,
    };
    let (mut low, mut high) = (0.1, 1.0);
    let mut best = followed;
    for _ in 0..12 {
        let mid = (low + high) / 2.0;
        let candidate = scaled(mid);
        if crop_within_bounds(&candidate, width, height, rotation) {
            best = candidate;
            low = mid;
        } else {
            high = mid;
        }
    }
    if low < 0.15 {
        return centered_crop(width, height, aspect_ratio, rotation);
    }
    Crop {
        x: best.x.ceil(),
        y: best.y.ceil(),
        width: best.width.floor(),
        height: best.height.floor(),
    }
}

pub fn straighten_adjustments(image: &DynamicImage, source_path: &str, adjustments: &mut Value) {
    let Some(rotation) =
        rotation_for_image(image, source_path, is_raw_file(source_path), adjustments)
    else {
        return;
    };

    let (image_width, image_height) = (image.width() as f64, image.height() as f64);
    let (width, height) = match adjustments["orientationSteps"].as_u64().unwrap_or(0) {
        1 | 3 => (image_height, image_width),
        _ => (image_width, image_height),
    };
    let previous_rotation = adjustments["rotation"].as_f64().unwrap_or(0.0);
    let current_crop: Option<Crop> = serde_json::from_value(adjustments["crop"].clone()).ok();
    let crop = crop_for_rotation(
        width,
        height,
        adjustments["aspectRatio"].as_f64(),
        rotation,
        current_crop,
        rotation - previous_rotation,
    );

    adjustments["rotation"] = json!(rotation);
    adjustments["crop"] = json!({
        "unit": "px",
        "x": crop.x,
        "y": crop.y,
        "width": crop.width,
        "height": crop.height,
    });
}

#[tauri::command]
pub fn calculate_auto_straighten(
    js_adjustments: Value,
    state: tauri::State<AppState>,
) -> Result<Option<f64>, String> {
    let (image, path, is_raw) = {
        let guard = state.original_image.lock().unwrap();
        let loaded = guard
            .as_ref()
            .ok_or("No image loaded for auto straighten")?;
        (loaded.image.clone(), loaded.path.clone(), loaded.is_raw)
    };
    Ok(rotation_for_image(&image, &path, is_raw, &js_adjustments))
}
