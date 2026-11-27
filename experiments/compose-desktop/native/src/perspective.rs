use std::ffi::c_int;

use anyhow::{Result, ensure};
use glam::{DMat3, DVec3};
use serde::{Deserialize, Serialize};

use crate::guided_perspective_math::{
    GuideLine, GuideOrientation, GuidePoint, compute_guided_homography, compute_max_inscribed_crop,
    is_line_valid,
};
use crate::raw::ffi_result;

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
struct Guide {
    orientation: GuideOrientation,
    points: [f32; 4],
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(transparent)]
pub(crate) struct PerspectiveGuides([Option<Guide>; 4]);

impl PerspectiveGuides {
    pub const WORDS: usize = 20;

    pub fn is_empty(&self) -> bool {
        self.0.iter().all(Option::is_none)
    }

    pub fn from_wire(values: &[f32]) -> Result<Self> {
        let mut guides = Self::default();
        for (slot, row) in guides.0.iter_mut().zip(values.chunks_exact(5)) {
            let orientation = match row[0] {
                0.0 => continue,
                1.0 => GuideOrientation::Vertical,
                2.0 => GuideOrientation::Horizontal,
                _ => anyhow::bail!("Invalid perspective guide type."),
            };
            let points = [row[1], row[2], row[3], row[4]];
            ensure!(
                points.iter().all(|v| (0.0..=1.0).contains(v)),
                "Invalid perspective guide points."
            );
            *slot = Some(Guide {
                orientation,
                points,
            });
        }
        for orientation in [GuideOrientation::Vertical, GuideOrientation::Horizontal] {
            ensure!(
                guides
                    .0
                    .iter()
                    .flatten()
                    .filter(|guide| guide.orientation == orientation)
                    .count()
                    <= 2,
                "Use at most two guides in each direction."
            );
        }
        Ok(guides)
    }

    pub fn wire(self) -> [f32; Self::WORDS] {
        let mut result = [0.0; Self::WORDS];
        for (slot, row) in self.0.into_iter().zip(result.chunks_exact_mut(5)) {
            let Some(guide) = slot else { continue };
            row[0] = match guide.orientation {
                GuideOrientation::Vertical => 1.0,
                GuideOrientation::Horizontal => 2.0,
            };
            row[1..].copy_from_slice(&guide.points);
        }
        result
    }

    pub fn overlay(self, turns: u8) -> ([f32; 16], [f32; 4]) {
        let mut points = [0.0; 16];
        let mut kinds = [0.0; 4];
        let orient = |x: f32, y: f32| match turns {
            1 => [1.0 - y, x],
            2 => [1.0 - x, 1.0 - y],
            3 => [y, 1.0 - x],
            _ => [x, y],
        };
        for (i, guide) in self.0.into_iter().enumerate() {
            let Some(guide) = guide else { continue };
            let [x1, y1, x2, y2] = guide.points;
            points[i * 4..i * 4 + 2].copy_from_slice(&orient(x1, y1));
            points[i * 4 + 2..i * 4 + 4].copy_from_slice(&orient(x2, y2));
            let vertical = (guide.orientation == GuideOrientation::Vertical) ^ (turns % 2 == 1);
            kinds[i] = if vertical { 1.0 } else { 2.0 };
        }
        (points, kinds)
    }

    fn forward(self, width: f64, height: f64) -> Option<[[f64; 3]; 3]> {
        if self.is_empty() {
            return None;
        }
        let lines: Vec<_> = self
            .0
            .into_iter()
            .flatten()
            .map(|guide| {
                let [x1, y1, x2, y2] = guide.points.map(f64::from);
                GuideLine {
                    id: String::new(),
                    orientation: guide.orientation,
                    p1: GuidePoint { x: x1, y: y1 },
                    p2: GuidePoint { x: x2, y: y2 },
                }
            })
            .collect();
        if lines.len() < 2 || !lines.iter().all(|line| is_line_valid(line, width, height)) {
            return None;
        }
        compute_guided_homography(&lines, width, height).map(|result| result.forward_h)
    }

    pub fn inverse(self, width: u32, height: u32) -> Option<DMat3> {
        let (width, height) = (f64::from(width), f64::from(height));
        let forward = self.forward(width, height)?;
        normalized_inverse(&forward, width, height)
    }

    pub(crate) fn safe_crop(self, width: f64, height: f64, angle: f32) -> Option<[f32; 4]> {
        let mut forward = self.forward(width, height)?;
        if angle != 0.0 {
            let (sin, cos) = f64::from(angle).to_radians().sin_cos();
            let rotation = DMat3::from_cols(
                DVec3::new(cos, sin, 0.0),
                DVec3::new(-sin, cos, 0.0),
                DVec3::Z,
            );
            forward = (rotation * DMat3::from_cols_array_2d(&forward).transpose())
                .transpose()
                .to_cols_array_2d();
        }
        let [left, top, w, h] = compute_max_inscribed_crop(&forward, width, height);
        let [right, bottom] = [left + w, top + h];
        let inverse = normalized_inverse(&forward, width, height)?;
        if w < 0.012
            || h < 0.012
            || ![left, top, right, bottom]
                .iter()
                .all(|v| (0.0..=1.0).contains(v))
        {
            return None;
        }
        for (x, y) in [(left, top), (right, top), (left, bottom), (right, bottom)] {
            let mapped = inverse * DVec3::new(x - 0.5, y - 0.5, 1.0);
            if mapped.z.abs() < 1e-9
                || (mapped.x / mapped.z).abs().max((mapped.y / mapped.z).abs()) > 0.50001
            {
                return None;
            }
        }
        Some([left as f32, top as f32, right as f32, bottom as f32])
    }
}

fn normalized_inverse(forward: &[[f64; 3]; 3], width: f64, height: f64) -> Option<DMat3> {
    // RapidRAW solves in centered pixel coordinates. The shader samples centered UVs.
    let transform = DMat3::from_cols_array_2d(forward).transpose();
    let to_pixels = DMat3::from_diagonal(DVec3::new(width, height, 1.0));
    let to_uv = DMat3::from_diagonal(DVec3::new(width.recip(), height.recip(), 1.0));
    let inverse = to_uv * transform.inverse() * to_pixels;
    inverse.is_finite().then_some(inverse)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn guided_perspective_crop(
    guides: *const [f32; PerspectiveGuides::WORDS],
    width: u32,
    height: u32,
    angle: f32,
    crop: *mut [f32; 4],
) -> c_int {
    ffi_result(-1, || {
        ensure!(
            !guides.is_null()
                && !crop.is_null()
                && width > 0
                && height > 0
                && (-30.0..=30.0).contains(&angle),
            "Invalid perspective input."
        );
        let guides = PerspectiveGuides::from_wire(unsafe { &*guides })?;
        let Some(bounds) = guides.safe_crop(f64::from(width), f64::from(height), angle) else {
            return Ok(0);
        };
        unsafe { *crop = bounds };
        Ok(1)
    })
}
