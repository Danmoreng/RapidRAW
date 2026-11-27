use std::ffi::c_int;
use std::slice;

use anyhow::ensure;
use image::{GrayImage, Luma, imageops};
use rayon::prelude::*;

use crate::export::fit_longest_edge;
use crate::lens::{DISTORTION, LensWarp};
use crate::raw::{RawFrame, ffi_result};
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

fn raw_proxy(raw: &RawFrame, corrections: u8) -> GrayImage {
    let [lr, lg, lb] = working_luma();
    let proxy = luma_proxy(raw.width, raw.height, |i| {
        let [r, g, b, _] = raw.rgba[i].map(|v| v.to_f32());
        srgb_encode((lr * r + lg * g + lb * b).clamp(0.0, 1.0))
    });
    let profile = raw
        .color
        .lens
        .filter(|profile| profile.distortion.is_some());
    let Some(profile) = profile.filter(|_| corrections & DISTORTION != 0) else {
        return proxy;
    };
    let warp = LensWarp::new(profile, raw.width, raw.height);
    let (w, h) = proxy.dimensions();
    let [width, height] = [raw.width as f32, raw.height as f32];
    let center = [width * 0.5, height * 0.5];
    let (sx, sy) = (width / w as f32, height / h as f32);
    GrayImage::from_fn(w, h, |x, y| {
        let point = [(x as f32 + 0.5) * sx - 0.5, (y as f32 + 0.5) * sy - 0.5];
        let [u, v] = warp.undistorted_source(point, center);
        let u = ((u + 0.5) / sx - 0.5).clamp(0.0, (w - 1) as f32);
        let v = ((v + 0.5) / sy - 0.5).clamp(0.0, (h - 1) as f32);
        imageops::interpolate_bilinear(&proxy, u, v).unwrap_or(Luma([0]))
    })
}

fn analyze(proxy: GrayImage, turns: c_int) -> f32 {
    let oriented = match turns {
        1 => imageops::rotate90(&proxy),
        2 => imageops::rotate180(&proxy),
        3 => imageops::rotate270(&proxy),
        _ => proxy,
    };
    detect_rotation(&oriented).map_or(f32::NAN, |angle| angle as f32)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_straighten_angle(
    raw: *const RawFrame,
    turns: c_int,
    lens_flags: c_int,
    angle: *mut f32,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !raw.is_null()
                && !angle.is_null()
                && (0..=3).contains(&turns)
                && (0..=7).contains(&lens_flags),
            "Invalid RAW straightening input."
        );
        let proxy = raw_proxy(unsafe { &*raw }, lens_flags as u8);
        unsafe { *angle = analyze(proxy, turns) };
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
        unsafe { *angle = analyze(proxy, turns) };
        Ok(0)
    })
}
