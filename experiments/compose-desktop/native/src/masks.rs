use anyhow::{Result, ensure};
use image::GrayImage;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::ffi::{c_int, c_void};

use crate::{
    healing::{HealingStroke, parse_healing},
    raw::{RawFrame, ffi_result},
    recipe::Edit,
    source_coordinates::SourceCoordinates,
};

// Shared with the original RapidRAW editor. Compose stores geometry in normalized source coordinates.
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/masks/morphology.rs"]
mod morphology;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/masks/shapes.rs"]
mod shapes;

pub(crate) const MAX_MASKS: usize = 8;
const MAX_POINTS: usize = 512;
const MAX_STROKES: usize = 128;
const MAX_TOTAL_POINTS: usize = 8192;

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(crate) enum Shape {
    Brush { strokes: Vec<Stroke> },
    Linear { start: [f32; 2], end: [f32; 2] },
    Radial { start: [f32; 2], end: [f32; 2], feather: f32 },
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct Stroke {
    points: Vec<[f32; 2]>,
    radius: f32,
    feather: f32,
    erase: bool,
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct LocalMask {
    pub shape: Shape,
    pub enabled: bool,
    pub inverted: bool,
    pub opacity: f32,
    pub exposure: f32,
    pub contrast: f32,
    pub highlights: f32,
    pub shadows: f32,
    pub saturation: f32,
}

#[derive(Default, Deserialize, Serialize)]
pub(crate) struct LocalWork {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub healing: Vec<HealingStroke>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub masks: Vec<LocalMask>,
}

pub(crate) fn parse_work(json: &str) -> Result<LocalWork> {
    if json.trim_start().starts_with('[') {
        return Ok(LocalWork { healing: parse_healing(json)?, masks: Vec::new() });
    }
    let work: LocalWork = serde_json::from_str(json)?;
    for stroke in &work.healing {
        stroke.validate()?;
    }
    validate(&work.masks)?;
    Ok(work)
}

pub(crate) fn validate(masks: &[LocalMask]) -> Result<()> {
    ensure!(masks.len() <= MAX_MASKS, "Too many local masks.");
    let valid_point = |p: &[f32; 2]| p.iter().all(|v| (0.0..=1.0).contains(v));
    let mut total_points = 0;
    for mask in masks {
        ensure!(
            (-5.0..=5.0).contains(&mask.exposure)
                && (0.0..=1.0).contains(&mask.opacity)
                && [mask.contrast, mask.highlights, mask.shadows, mask.saturation]
                    .iter().all(|v| (-1.0..=1.0).contains(v)),
            "Invalid local adjustments."
        );
        match &mask.shape {
            Shape::Brush { strokes } => {
                ensure!(strokes.len() <= MAX_STROKES, "Too many brush strokes in this mask.");
                for stroke in strokes {
                    ensure!(
                        (1..=MAX_POINTS).contains(&stroke.points.len())
                            && stroke.points.iter().all(valid_point)
                            && (0.003..=0.25).contains(&stroke.radius)
                            && (0.0..=1.0).contains(&stroke.feather),
                        "Invalid mask brush stroke."
                    );
                    total_points += stroke.points.len();
                }
            }
            Shape::Linear { start, end } | Shape::Radial { start, end, .. } => {
                ensure!(valid_point(start) && valid_point(end), "Invalid mask gradient.");
                if let Shape::Radial { feather, .. } = &mask.shape {
                    ensure!((0.0..=1.0).contains(feather), "Invalid mask feather.");
                }
            }
        }
    }
    ensure!(total_points <= MAX_TOTAL_POINTS, "Too many points in the brush masks.");
    Ok(())
}

impl Shape {
    pub(crate) fn rasterize(&self, [width, height]: [u32; 2]) -> GrayImage {
        let [w, h] = [width as f32, height as f32];
        let pixel = |p: &[f32; 2]| [p[0] * (w - 1.0), p[1] * (h - 1.0)];
        match self {
            Self::Brush { strokes } => {
                let lines: Vec<_> = strokes.iter().map(|stroke| {
                    let points: Vec<_> = stroke.points.iter().map(|p| {
                        let [x, y] = pixel(p);
                        json!({"x": x, "y": y})
                    }).collect();
                    json!({
                        "tool": if stroke.erase { "eraser" } else { "brush" },
                        "brushSize": 2.0 * stroke.radius * w.min(h),
                        "feather": stroke.feather,
                        "points": points,
                    })
                }).collect();
                shapes::generate_brush_bitmap(&json!({"lines": lines}), width, height, 1.0, (0.0, 0.0))
            }
            Self::Linear { start, end } => {
                let [sx, sy] = pixel(start);
                let [ex, ey] = pixel(end);
                let [dx, dy] = [ex - sx, ey - sy];
                // Upstream takes a contour through the midpoint. The drag runs along its normal.
                let [x, y] = [(sx + ex) * 0.5, (sy + ey) * 0.5];
                shapes::generate_linear_bitmap(
                    &json!({"startX": x, "startY": y, "endX": x + dy, "endY": y - dx,
                        "range": dx.hypot(dy) * 0.5}),
                    width, height, 1.0, (0.0, 0.0),
                )
            }
            Self::Radial { start, end, feather } => {
                let [x, y] = pixel(start);
                let [ex, ey] = pixel(end);
                shapes::generate_radial_bitmap(
                    &json!({"centerX": x, "centerY": y, "radiusX": (ex - x).abs().max(1.0),
                        "radiusY": (ey - y).abs().max(1.0), "rotation": 0.0, "feather": feather}),
                    width, height, 1.0, (0.0, 0.0),
                )
            }
        }
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn local_mask_map_points(
    frame: *const c_void, width: u32, height: u32, edit: *const f32, edit_len: usize,
    points: *mut [f32; 2], count: usize,
) -> c_int {
    ffi_result(1, || {
        ensure!(width > 0 && height > 0 && !points.is_null() && (1..=MAX_POINTS).contains(&count),
            "Invalid mask gesture.");
        let edit = unsafe { Edit::read_wire(edit, edit_len) }?;
        let raw = unsafe { frame.cast::<RawFrame>().as_ref() };
        let coordinates = SourceCoordinates::new(width, height, edit, raw.and_then(|raw| raw.color.lens));
        for point in unsafe { std::slice::from_raw_parts_mut(points, count) } {
            *point = coordinates.normalized_at(*point).unwrap_or([-1.0; 2]);
        }
        Ok(0)
    })
}
