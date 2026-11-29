use anyhow::{Context, Result, ensure};
use image::{
    GrayImage, ImageDecoder, ImageEncoder,
    codecs::png::{PngDecoder, PngEncoder},
    imageops::{self, FilterType},
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    ffi::{c_int, c_void},
    io::Cursor,
};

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
pub(crate) const MAX_MASK_EDGE: u32 = 1536;
const MAX_ENCODED_MASK: usize = 3_200_000;
const MAX_REFINEMENTS: usize = 24;

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(crate) enum Shape {
    Brush {
        strokes: Vec<Stroke>,
    },
    Linear {
        start: [f32; 2],
        end: [f32; 2],
    },
    Radial {
        start: [f32; 2],
        end: [f32; 2],
        feather: f32,
    },
    Automatic {
        method: AutomaticMethod,
        bitmap: MaskBitmap,
    },
    Whole,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum AutomaticMethod {
    Subject,
    Foreground,
    Sky,
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(transparent)]
pub(crate) struct MaskBitmap(String);

impl MaskBitmap {
    pub(crate) fn encode(mask: &GrayImage) -> Result<Self> {
        ensure!(
            mask.width().max(mask.height()) <= MAX_MASK_EDGE,
            "Automatic mask is too large."
        );
        let mut png = Vec::new();
        PngEncoder::new(&mut png).write_image(
            mask.as_raw(),
            mask.width(),
            mask.height(),
            image::ExtendedColorType::L8,
        )?;
        Ok(Self(base64::encode(png)))
    }

    fn decode(&self) -> Result<GrayImage> {
        ensure!(
            self.0.len() <= MAX_ENCODED_MASK,
            "Automatic mask is too large."
        );
        let bytes = base64::decode(&self.0).context("Invalid automatic mask encoding.")?;
        let mut limits = image::Limits::default();
        limits.max_image_width = Some(MAX_MASK_EDGE);
        limits.max_image_height = Some(MAX_MASK_EDGE);
        limits.max_alloc = Some(8 * 1024 * 1024);
        let decoder = PngDecoder::with_limits(Cursor::new(bytes), limits)
            .context("Invalid automatic mask image.")?;
        let (width, height) = decoder.dimensions();
        ensure!(
            (1..=MAX_MASK_EDGE).contains(&width)
                && (1..=MAX_MASK_EDGE).contains(&height)
                && decoder.color_type() == image::ColorType::L8,
            "Invalid automatic mask dimensions or format."
        );
        let mut pixels = vec![0; (width * height) as usize];
        decoder.read_image(&mut pixels)?;
        GrayImage::from_raw(width, height, pixels).context("Invalid automatic mask image.")
    }
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct Stroke {
    points: Vec<[f32; 2]>,
    radius: f32,
    feather: f32,
    erase: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
enum Combine {
    Add,
    Subtract,
    Intersect,
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct MaskRefinement {
    operation: Combine,
    stroke: Stroke,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct RangeSample {
    point: [f32; 2],
    tolerance: f32,
}

impl RangeSample {
    fn validate(self) -> Result<()> {
        ensure!(
            self.point.iter().all(|v| (0.0..=1.0).contains(v))
                && (0.0..=1.0).contains(&self.tolerance),
            "Invalid mask sample or tolerance."
        );
        Ok(())
    }

    fn from_wire([x, y, tolerance, enabled]: [f32; 4]) -> Result<Option<Self>> {
        ensure!(matches!(enabled, 0.0 | 1.0), "Invalid range mask state.");
        if enabled == 0.0 {
            return Ok(None);
        }
        let sample = Self { point: [x, y], tolerance };
        sample.validate()?;
        Ok(Some(sample))
    }

    fn values(self) -> [f32; 4] {
        [self.point[0], self.point[1], self.tolerance, 1.0]
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Deserialize, Serialize)]
pub(crate) struct MaskRanges {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    color: Option<RangeSample>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    luminance: Option<RangeSample>,
}

impl MaskRanges {
    fn is_empty(&self) -> bool {
        self.color.is_none() && self.luminance.is_none()
    }

    pub(crate) fn from_wire([cx, cy, ct, ce, lx, ly, lt, le]: [f32; 8]) -> Result<Self> {
        Ok(Self {
            color: RangeSample::from_wire([cx, cy, ct, ce])?,
            luminance: RangeSample::from_wire([lx, ly, lt, le])?,
        })
    }

    pub(crate) fn values(self) -> [[f32; 4]; 2] {
        [
            self.color.map_or([0.0; 4], RangeSample::values),
            self.luminance.map_or([0.0; 4], RangeSample::values),
        ]
    }
}

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
pub(crate) struct LocalMask {
    pub shape: Shape,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub refinements: Vec<MaskRefinement>,
    #[serde(default, skip_serializing_if = "MaskRanges::is_empty")]
    pub ranges: MaskRanges,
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
        return Ok(LocalWork {
            healing: parse_healing(json)?,
            masks: Vec::new(),
        });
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
    let validate_stroke = |stroke: &Stroke| -> Result<usize> {
        ensure!(
            (1..=MAX_POINTS).contains(&stroke.points.len())
                && stroke.points.iter().all(valid_point)
                && (0.003..=0.25).contains(&stroke.radius)
                && (0.0..=1.0).contains(&stroke.feather),
            "Invalid mask brush stroke."
        );
        Ok(stroke.points.len())
    };
    let mut total_points = 0;
    for mask in masks {
        ensure!(
            (-5.0..=5.0).contains(&mask.exposure)
                && (0.0..=1.0).contains(&mask.opacity)
                && [
                    mask.contrast,
                    mask.highlights,
                    mask.shadows,
                    mask.saturation
                ]
                .iter()
                .all(|v| (-1.0..=1.0).contains(v)),
            "Invalid local adjustments."
        );
        match &mask.shape {
            Shape::Brush { strokes } => {
                ensure!(
                    strokes.len() <= MAX_STROKES,
                    "Too many brush strokes in this mask."
                );
                for stroke in strokes {
                    total_points += validate_stroke(stroke)?;
                }
            }
            Shape::Linear { start, end } | Shape::Radial { start, end, .. } => {
                ensure!(
                    valid_point(start) && valid_point(end),
                    "Invalid mask gradient."
                );
                if let Shape::Radial { feather, .. } = &mask.shape {
                    ensure!((0.0..=1.0).contains(feather), "Invalid mask feather.");
                }
            }
            Shape::Automatic { bitmap, .. } => {
                ensure!(
                    bitmap.0.len() <= MAX_ENCODED_MASK,
                    "Automatic mask is too large."
                );
            }
            Shape::Whole => {}
        }
        mask.validate_ranges(mask.ranges)?;
        ensure!(
            mask.refinements.len() <= MAX_REFINEMENTS,
            "Too many mask refinements."
        );
        for component in &mask.refinements {
            ensure!(!component.stroke.erase, "Invalid mask refinement.");
            total_points += validate_stroke(&component.stroke)?;
        }
    }
    ensure!(
        total_points <= MAX_TOTAL_POINTS,
        "Too many points in the brush masks."
    );
    Ok(())
}

impl LocalMask {
    pub(crate) fn shares_geometry(&self, other: &Self) -> bool {
        self.shape == other.shape && self.refinements == other.refinements
    }

    pub(crate) fn uses_extended_mask(&self) -> bool {
        matches!(self.shape, Shape::Automatic { .. }) || !self.refinements.is_empty()
    }

    pub(crate) fn uses_sky_mask(&self) -> bool {
        matches!(self.shape, Shape::Automatic { method: AutomaticMethod::Sky, .. })
    }

    pub(crate) fn uses_range_mask(&self) -> bool {
        !self.ranges.is_empty()
    }

    pub(crate) fn uses_bitmap(&self) -> bool {
        !matches!(self.shape, Shape::Whole) || !self.refinements.is_empty()
    }

    pub(crate) fn validate_ranges(&self, ranges: MaskRanges) -> Result<()> {
        for sample in [ranges.color, ranges.luminance].into_iter().flatten() {
            sample.validate()?;
        }
        Ok(())
    }

    pub(crate) fn rasterize(&self, size: [u32; 2]) -> Result<GrayImage> {
        let mut coverage = self.shape.rasterize(size)?;
        for component in &self.refinements {
            let brush = rasterize_brush(std::slice::from_ref(&component.stroke), size);
            for (value, &part) in coverage
                .as_flat_samples_mut()
                .samples
                .iter_mut()
                .zip(brush.as_raw())
            {
                *value = match component.operation {
                    Combine::Add => (*value).max(part),
                    Combine::Subtract => value.saturating_sub(part),
                    Combine::Intersect => (*value).min(part),
                };
            }
        }
        Ok(coverage)
    }
}

fn rasterize_brush(strokes: &[Stroke], [width, height]: [u32; 2]) -> GrayImage {
    let [w, h] = [width as f32, height as f32];
    let lines: Vec<_> = strokes
        .iter()
        .map(|stroke| {
            let points: Vec<_> = stroke
                .points
                .iter()
                .map(|[x, y]| json!({"x": x * (w - 1.0), "y": y * (h - 1.0)}))
                .collect();
            json!({
                "tool": if stroke.erase { "eraser" } else { "brush" },
                "brushSize": 2.0 * stroke.radius * w.min(h),
                "feather": stroke.feather,
                "points": points,
            })
        })
        .collect();
    shapes::generate_brush_bitmap(&json!({"lines": lines}), width, height, 1.0, (0.0, 0.0))
}

impl Shape {
    fn rasterize(&self, [width, height]: [u32; 2]) -> Result<GrayImage> {
        let [w, h] = [width as f32, height as f32];
        let pixel = |p: &[f32; 2]| [p[0] * (w - 1.0), p[1] * (h - 1.0)];
        Ok(match self {
            Self::Whole => GrayImage::from_pixel(width, height, image::Luma([255])),
            Self::Brush { strokes } => rasterize_brush(strokes, [width, height]),
            Self::Linear { start, end } => {
                let [sx, sy] = pixel(start);
                let [ex, ey] = pixel(end);
                let [dx, dy] = [ex - sx, ey - sy];
                // Upstream takes a contour through the midpoint. The drag runs along its normal.
                let [x, y] = [(sx + ex) * 0.5, (sy + ey) * 0.5];
                shapes::generate_linear_bitmap(
                    &json!({"startX": x, "startY": y, "endX": x + dy, "endY": y - dx,
                        "range": dx.hypot(dy) * 0.5}),
                    width,
                    height,
                    1.0,
                    (0.0, 0.0),
                )
            }
            Self::Radial {
                start,
                end,
                feather,
            } => {
                let [x, y] = pixel(start);
                let [ex, ey] = pixel(end);
                shapes::generate_radial_bitmap(
                    &json!({"centerX": x, "centerY": y, "radiusX": (ex - x).abs().max(1.0),
                        "radiusY": (ey - y).abs().max(1.0), "rotation": 0.0, "feather": feather}),
                    width,
                    height,
                    1.0,
                    (0.0, 0.0),
                )
            }
            Self::Automatic { bitmap, .. } => {
                let mask = bitmap.decode()?;
                imageops::resize(&mask, width, height, FilterType::Triangle)
            }
        })
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn local_mask_map_points(
    frame: *const c_void,
    width: u32,
    height: u32,
    edit: *const f32,
    edit_len: usize,
    points: *mut [f32; 2],
    count: usize,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            width > 0 && height > 0 && !points.is_null() && (1..=MAX_POINTS).contains(&count),
            "Invalid mask gesture."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_len) }?;
        let raw = unsafe { frame.cast::<RawFrame>().as_ref() };
        let coordinates =
            SourceCoordinates::new(width, height, edit, raw.and_then(|raw| raw.color.lens));
        for point in unsafe { std::slice::from_raw_parts_mut(points, count) } {
            *point = coordinates.normalized_at(*point).unwrap_or([-1.0; 2]);
        }
        Ok(0)
    })
}
