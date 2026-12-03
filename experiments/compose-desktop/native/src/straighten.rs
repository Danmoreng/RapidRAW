use std::ffi::c_int;
use std::slice;

use anyhow::ensure;
use image::{GrayImage, Luma, imageops};
use rayon::prelude::*;

use crate::export::fit_longest_edge;
use crate::lens::{DISTORTION, LensWarp};
use crate::perspective::PerspectiveGuides;
use crate::raw::{RawFrame, ffi_result};
use crate::recipe::Edit;
use crate::render::color_space::{srgb_encode, working_luma};
use crate::straighten_detection::{ANALYSIS_MAX_DIM, detect_rotation};

// Build a bounded CPU proxy from pixels the editor already owns.
fn luma_proxy(width: u32, height: u32, luma: impl Fn(usize) -> f32 + Sync) -> GrayImage {
    let (w, h) = fit_longest_edge(width, height, ANALYSIS_MAX_DIM);
    let boundary = |coordinate: u32, source: u32, reduced: u32| {
        (u64::from(coordinate) * u64::from(source) / u64::from(reduced)) as u32
    };
    let pixels = (0..w * h)
        .into_par_iter()
        .map(|i| {
            let (x, y) = (i % w, i / w);
            let left = boundary(x, width, w);
            let right = boundary(x + 1, width, w);
            let top = boundary(y, height, h);
            let bottom = boundary(y + 1, height, h);
            let mut sum = 0.0;
            for row in top..bottom {
                for col in left..right {
                    sum += luma(row as usize * width as usize + col as usize);
                }
            }
            let mean = sum / ((right - left) as f32 * (bottom - top) as f32);
            (mean.clamp(0.0, 1.0) * 255.0).round() as u8
        })
        .collect();
    GrayImage::from_raw(w, h, pixels).expect("one value per proxy pixel")
}

fn raw_proxy(raw: &RawFrame, corrections: u8, distortion: f32) -> GrayImage {
    let [lr, lg, lb] = working_luma();
    let proxy = luma_proxy(raw.width, raw.height, |i| {
        let [r, g, b, _] = raw.rgba[i].map(|v| v.to_f32());
        srgb_encode((lr * r + lg * g + lb * b).clamp(0.0, 1.0))
    });
    let profile = raw
        .color
        .lens
        .filter(|profile| profile.distortion.is_some());
    let Some(warp) = profile.filter(|_| corrections & DISTORTION != 0)
        .and_then(|profile| LensWarp::new(profile, raw.width, raw.height)
            .distortion_for_edit(corrections, distortion)) else {
        return proxy;
    };
    let (w, h) = proxy.dimensions();
    let [width, height] = [raw.width as f32, raw.height as f32];
    let center = [width * 0.5, height * 0.5];
    let (sx, sy) = (width / w as f32, height / h as f32);
    GrayImage::from_fn(w, h, |x, y| {
        let point = [(x as f32 + 0.5) * sx - 0.5, (y as f32 + 0.5) * sy - 0.5];
        let [u, v] = warp.source_point(point, center);
        let u = ((u + 0.5) / sx - 0.5).clamp(0.0, (w - 1) as f32);
        let v = ((v + 0.5) / sy - 0.5).clamp(0.0, (h - 1) as f32);
        imageops::interpolate_bilinear(&proxy, u, v).unwrap_or(Luma([0]))
    })
}

fn corrected_proxy(proxy: GrayImage, guides: PerspectiveGuides) -> Option<GrayImage> {
    if guides.is_empty() {
        return Some(proxy);
    }
    let (w, h) = proxy.dimensions();
    let inverse = guides.inverse(w, h)?;
    let [width, height] = [f64::from(w), f64::from(h)];
    let [left, top, right, bottom] = guides.safe_crop(width, height, 0.0)?.map(f64::from);
    let (x0, y0) = ((left * width).ceil(), (top * height).ceil());
    let out_w = ((right * width).floor() - x0) as u32;
    let out_h = ((bottom * height).floor() - y0) as u32;
    Some(GrayImage::from_fn(out_w, out_h, |x, y| {
        let centered = glam::DVec3::new(
            (x0 + f64::from(x) + 0.5) / width - 0.5,
            (y0 + f64::from(y) + 0.5) / height - 0.5,
            1.0,
        );
        let sample = inverse * centered;
        let u = ((sample.x / sample.z + 0.5) * width - 0.5).clamp(0.0, width - 1.0);
        let v = ((sample.y / sample.z + 0.5) * height - 0.5).clamp(0.0, height - 1.0);
        imageops::interpolate_bilinear(&proxy, u as f32, v as f32).unwrap_or(Luma([0]))
    }))
}

fn analyze(
    proxy: GrayImage,
    turns: c_int,
    guides: Option<&[f32; PerspectiveGuides::WORDS]>,
) -> anyhow::Result<f32> {
    let guides = guides
        .map(|values| PerspectiveGuides::from_wire(values))
        .transpose()?
        .unwrap_or_default();
    let Some(proxy) = corrected_proxy(proxy, guides) else {
        return Ok(f32::NAN);
    };
    let oriented = match turns {
        1 => imageops::rotate90(&proxy),
        2 => imageops::rotate180(&proxy),
        3 => imageops::rotate270(&proxy),
        _ => proxy,
    };
    Ok(detect_rotation(&oriented).map_or(f32::NAN, |angle| angle as f32))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_straighten_angle(
    raw: *const RawFrame,
    turns: c_int,
    lens_flags: c_int,
    angle: *mut f32,
) -> c_int {
    unsafe { raw_straighten_angle_v2(raw, turns, lens_flags, std::ptr::null(), angle) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_straighten_angle_v2(
    raw: *const RawFrame,
    turns: c_int,
    lens_flags: c_int,
    guides: *const [f32; PerspectiveGuides::WORDS],
    angle: *mut f32,
) -> c_int {
    unsafe { raw_straighten_angle_v3(raw, turns, lens_flags, 0.0, guides, angle) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_straighten_angle_v3(
    raw: *const RawFrame,
    turns: c_int,
    lens_flags: c_int,
    distortion: f32,
    guides: *const [f32; PerspectiveGuides::WORDS],
    angle: *mut f32,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !raw.is_null()
                && !angle.is_null()
                && (0..=3).contains(&turns)
                && (0..=c_int::from(Edit::LEGACY_LENS_FLAGS)).contains(&lens_flags)
                && (-100.0..=100.0).contains(&distortion),
            "Invalid RAW straightening input."
        );
        let proxy = raw_proxy(unsafe { &*raw }, lens_flags as u8, distortion);
        unsafe { *angle = analyze(proxy, turns, guides.as_ref())? };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raster_straighten_angle(
    rgba: *const [u8; 4],
    length: usize,
    width: u32,
    height: u32,
    turns: c_int,
    angle: *mut f32,
) -> c_int {
    unsafe {
        raster_straighten_angle_v2(rgba, length, width, height, turns, std::ptr::null(), angle)
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raster_straighten_angle_v2(
    rgba: *const [u8; 4],
    length: usize,
    width: u32,
    height: u32,
    turns: c_int,
    guides: *const [f32; PerspectiveGuides::WORDS],
    angle: *mut f32,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !rgba.is_null()
                && !angle.is_null()
                && width > 0
                && height > 0
                && (0..=3).contains(&turns)
                && length as u64 % 4 == 0
                && u64::from(width) * u64::from(height) == length as u64 / 4,
            "Invalid raster straightening input."
        );
        let pixels = unsafe { slice::from_raw_parts(rgba, length / 4) };
        let proxy = luma_proxy(width, height, |i| {
            let [r, g, b, alpha] = pixels[i].map(|value| f32::from(value) / 255.0);
            (0.2126 * r + 0.7152 * g + 0.0722 * b) * alpha + (35.0 / 255.0) * (1.0 - alpha)
        });
        unsafe { *angle = analyze(proxy, turns, guides.as_ref())? };
        Ok(0)
    })
}
