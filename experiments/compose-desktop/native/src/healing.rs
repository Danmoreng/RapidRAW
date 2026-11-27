use std::collections::HashMap;
use std::ffi::{CString, c_char, c_int};
use std::slice;

use anyhow::{Context, Result, ensure};
use image::{GrayImage, RgbImage};
use rayon::prelude::*;
use serde::{Deserialize, Serialize};

use crate::clone_heal::{find_source_offset, solve_patch_correction};
use crate::export::fit_longest_edge;
use crate::raw::{RawFrame, ffi_result};
use crate::render::color_space::{srgb_decode, srgb_encode};

const MATCH_EDGE: u32 = 896;
const MAX_POINTS: usize = 4096;
const MAX_STROKE_PIXELS: usize = 1_000_000;
pub(crate) const MAX_RADIUS: f32 = 0.1;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(crate) struct HealingStroke {
    // Sensor UV, before crop, perspective, lens correction or rotation.
    points: Vec<[f32; 2]>,
    // Fraction of the shorter source edge.
    radius: f32,
    offset: [f32; 2],
}

impl HealingStroke {
    pub fn validate(&self) -> Result<()> {
        validate_brush(&self.points, self.radius)?;
        ensure!(
            self.offset.iter().all(|v| (-1.0..=1.0).contains(v)) && self.offset != [0.0; 2],
            "Invalid healing source offset."
        );
        Ok(())
    }
}

pub(crate) fn parse_healing(json: &str) -> Result<Vec<HealingStroke>> {
    let strokes: Vec<HealingStroke> =
        serde_json::from_str(json).context("Invalid healing recipe.")?;
    for stroke in &strokes {
        stroke.validate()?;
    }
    Ok(strokes)
}

fn validate_brush(points: &[[f32; 2]], radius: f32) -> Result<()> {
    ensure!(
        (1..=MAX_POINTS).contains(&points.len())
            && radius > 0.0
            && radius <= MAX_RADIUS
            && points
                .iter()
                .flatten()
                .all(|value| (0.0..=1.0).contains(value)),
        "Invalid healing brush stroke."
    );
    Ok(())
}

#[derive(Clone, Copy)]
struct Mark {
    x: u32,
    y: u32,
    opacity: u8,
}

fn brush_marks(points: &[[f32; 2]], radius: f32, width: u32, height: u32) -> Result<Vec<Mark>> {
    let radius = (radius * width.min(height) as f32).max(1.0);
    let points: Vec<_> = points
        .iter()
        .map(|&[u, v]| [u * width as f32 - 0.5, v * height as f32 - 0.5])
        .collect();
    let mut marks = HashMap::<(u32, u32), u8>::new();
    let fade = (radius * 0.18).max(0.75);
    // Subdivide long segments so a diagonal across the frame visits local boxes.
    let stride = radius.max(4.0);
    let mut paint_segment = |a: [f32; 2], b: [f32; 2]| -> Result<()> {
        let [dx, dy] = [b[0] - a[0], b[1] - a[1]];
        let n = (dx.hypot(dy) / stride).ceil().max(1.0) as u32;
        for i in 0..n {
            let first = i as f32 / n as f32;
            let last = (i + 1) as f32 / n as f32;
            let [ax, ay] = [a[0] + dx * first, a[1] + dy * first];
            let [bx, by] = [a[0] + dx * last, a[1] + dy * last];
            let min_x = (ax.min(bx) - radius).floor().clamp(0.0, (width - 1) as f32) as u32;
            let max_x = (ax.max(bx) + radius).ceil().clamp(0.0, (width - 1) as f32) as u32;
            let min_y = (ay.min(by) - radius)
                .floor()
                .clamp(0.0, (height - 1) as f32) as u32;
            let max_y = (ay.max(by) + radius).ceil().clamp(0.0, (height - 1) as f32) as u32;
            let [sx, sy] = [bx - ax, by - ay];
            let magnitude = (sx * sx + sy * sy).max(f32::EPSILON);
            for y in min_y..=max_y {
                for x in min_x..=max_x {
                    let (local_x, local_y) = (x as f32 - ax, y as f32 - ay);
                    let t = ((local_x * sx + local_y * sy) / magnitude).clamp(0.0, 1.0);
                    let distance_sq = (local_x - sx * t).powi(2) + (local_y - sy * t).powi(2);
                    if distance_sq >= radius * radius {
                        continue;
                    }
                    let w = ((radius - distance_sq.sqrt()) / fade).min(1.0);
                    let opacity = (255.0 * w * w * (3.0 - 2.0 * w)).round() as u8;
                    if opacity > 0 {
                        let prior = marks.entry((y, x)).or_default();
                        *prior = (*prior).max(opacity);
                    }
                }
            }
            ensure!(
                marks.len() <= MAX_STROKE_PIXELS,
                "This stroke covers too much of the image. Use smaller strokes."
            );
        }
        Ok(())
    };
    if points.len() == 1 {
        paint_segment(points[0], points[0])?;
    } else {
        for segment in points.windows(2) {
            paint_segment(segment[0], segment[1])?;
        }
    }
    let mut marks: Vec<_> = marks
        .into_iter()
        .map(|((y, x), opacity)| Mark { x, y, opacity })
        .collect();
    marks.sort_unstable_by_key(|mark| (mark.y, mark.x));
    Ok(marks)
}

fn plan_stroke(
    width: u32,
    height: u32,
    read: impl Fn(u32, u32) -> [f32; 4] + Sync,
    points: Vec<[f32; 2]>,
    radius: f32,
    variant: usize,
) -> Result<HealingStroke> {
    validate_brush(&points, radius)?;
    let (w, h) = fit_longest_edge(width, height, MATCH_EDGE);
    let marks = brush_marks(&points, radius, w, h)?;
    let mut mask = GrayImage::new(w, h);
    let bounds = marks.iter().fold((w, 0, h, 0), |b, mark| {
        mask.get_pixel_mut(mark.x, mark.y)[0] = mark.opacity;
        (
            b.0.min(mark.x),
            b.1.max(mark.x),
            b.2.min(mark.y),
            b.3.max(mark.y),
        )
    });
    ensure!(!marks.is_empty(), "The healing stroke is empty.");
    let coordinate = |value: u32, side: u32, max: u32| {
        (((u64::from(value) * 2 + 1) * u64::from(max)) / (2 * u64::from(side))) as u32
    };
    let pixels: Vec<[u8; 3]> = (0..w * h)
        .into_par_iter()
        .map(|index| {
            let x = coordinate(index % w, w, width);
            let y = coordinate(index / w, h, height);
            let color = read(x, y);
            [0, 1, 2].map(|c| (srgb_encode(color[c].clamp(0.0, 1.0)) * 255.0).round() as u8)
        })
        .collect();
    let proxy = RgbImage::from_raw(w, h, bytemuck::cast_slice(&pixels).to_vec())
        .context("Invalid healing proxy.")?;
    let bounds = (
        bounds.0 as usize,
        bounds.1 as usize,
        bounds.2 as usize,
        bounds.3 as usize,
    );
    let (dx, dy) = find_source_offset(
        &proxy,
        &mask,
        bounds,
        (0, 0, i64::from(w), i64::from(h)),
        true,
        variant,
    )
    .context("Could not find a matching area near this stroke.")?;
    let stroke = HealingStroke {
        points,
        radius,
        offset: [dx as f32 / w as f32, dy as f32 / h as f32],
    };
    stroke.validate()?;
    Ok(stroke)
}

fn render_stroke(
    width: u32,
    height: u32,
    read: impl Fn(u32, u32) -> [f32; 4] + Sync,
    stroke: &HealingStroke,
) -> Result<Vec<(Mark, [f32; 4])>> {
    let marks = brush_marks(&stroke.points, stroke.radius, width, height)?;
    let positions = marks.iter().map(|mark| (mark.y, mark.x)).collect();
    let dx = (stroke.offset[0] * width as f32).round() as i64;
    let dy = (stroke.offset[1] * height as f32).round() as i64;
    let read_donor = |x: i64, y: i64| {
        read(
            (x + dx).clamp(0, i64::from(width - 1)) as u32,
            (y + dy).clamp(0, i64::from(height - 1)) as u32,
        )
    };
    let difference = |x: i64, y: i64| {
        let src = read_donor(x, y);
        let dst = read(x as u32, y as u32);
        [dst[0] - src[0], dst[1] - src[1], dst[2] - src[2]]
    };
    let correction = solve_patch_correction(width, height, positions, difference, 0.01 / 255.0);
    Ok(marks
        .into_par_iter()
        .map(|mark| {
            let dest = read(mark.x, mark.y);
            let donor = read_donor(i64::from(mark.x), i64::from(mark.y));
            let shift = correction(mark.x, mark.y);
            let alpha = f32::from(mark.opacity) / 255.0;
            let mut pixel = dest;
            for c in 0..3 {
                pixel[c] += ((donor[c] + shift[c]) - dest[c]) * alpha;
            }
            (mark, pixel)
        })
        .collect())
}

pub(crate) fn apply_healing(
    rgba: &mut [[f32; 4]],
    width: u32,
    height: u32,
    strokes: &[HealingStroke],
    mut check_cancel: impl FnMut() -> Result<()>,
) -> Result<()> {
    let index = |x: u32, y: u32| y as usize * width as usize + x as usize;
    for stroke in strokes {
        check_cancel()?;
        let patch = render_stroke(width, height, |x, y| rgba[index(x, y)], stroke)?;
        for (mark, color) in patch {
            rgba[index(mark.x, mark.y)] = color;
        }
    }
    check_cancel()
}

unsafe fn read_points(points: *const [f32; 2], count: usize) -> Result<Vec<[f32; 2]>> {
    ensure!(
        !points.is_null() && (1..=MAX_POINTS).contains(&count),
        "Invalid brush points."
    );
    Ok(unsafe { slice::from_raw_parts(points, count) }.to_vec())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn heal_plan_raw(
    raw: *const RawFrame,
    points: *const [f32; 2],
    count: usize,
    radius: f32,
    variant: u32,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !raw.is_null() && !output.is_null(),
            "Invalid RAW healing source."
        );
        let raw = unsafe { &*raw };
        let stroke = plan_stroke(
            raw.width,
            raw.height,
            |x, y| raw.rgba[y as usize * raw.width as usize + x as usize].map(|v| v.to_f32()),
            unsafe { read_points(points, count)? },
            radius,
            variant as usize,
        )?;
        unsafe { *output = CString::new(serde_json::to_vec(&stroke)?)?.into_raw() };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn heal_plan_raster(
    rgba: *const [u8; 4],
    length: usize,
    width: u32,
    height: u32,
    points: *const [f32; 2],
    count: usize,
    radius: f32,
    variant: u32,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !rgba.is_null()
                && !output.is_null()
                && width > 0
                && height > 0
                && length % 4 == 0
                && u64::from(width) * u64::from(height) == length as u64 / 4,
            "Invalid raster healing source."
        );
        let rgba = unsafe { slice::from_raw_parts(rgba, length / 4) };
        let stroke = plan_stroke(
            width,
            height,
            |x, y| {
                let p =
                    rgba[y as usize * width as usize + x as usize].map(|v| f32::from(v) / 255.0);
                [
                    srgb_decode(p[0]),
                    srgb_decode(p[1]),
                    srgb_decode(p[2]),
                    p[3],
                ]
            },
            unsafe { read_points(points, count)? },
            radius,
            variant as usize,
        )?;
        unsafe { *output = CString::new(serde_json::to_vec(&stroke)?)?.into_raw() };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn heal_free_plan(plan: *mut c_char) {
    if !plan.is_null() {
        drop(unsafe { CString::from_raw(plan) });
    }
}
