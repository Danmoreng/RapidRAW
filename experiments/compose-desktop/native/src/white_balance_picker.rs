use std::ffi::c_int;

use anyhow::{Result, ensure};

use crate::decode::white_balance::{
    MIRED_PER_RELATIVE_UNIT, TINT_PER_RELATIVE_UNIT, pick_white_balance,
};
use crate::lens::{DISTORTION, LensWarp};
use crate::raw::{RawFrame, ffi_result};
use crate::recipe::Edit;

fn balance_at(raw: &RawFrame, uv: [f32; 2], edit: Edit) -> Result<[f32; 2]> {
    ensure!(
        uv.into_iter().all(|v| (0.0..=1.0).contains(&v)),
        "Choose a point on the developed photo."
    );
    // Reverse the same crop, quarter-turn and straighten transforms as edited_pixel.
    let [u, v] = uv;
    let [u, v] = match edit.quarter_turns {
        1 => [v, 1.0 - u],
        2 => [1.0 - u, 1.0 - v],
        3 => [1.0 - v, u],
        _ => [u, v],
    };
    let [left, top, right, bottom] = edit.crop;
    let [width, height] = [raw.width as f32, raw.height as f32];
    let center = [width * 0.5, height * 0.5];
    let x = (left + (right - left) * u - 0.5) * width;
    let y = (top + (bottom - top) * v - 0.5) * height;
    let (sin, cos) = edit.angle.to_radians().sin_cos();
    let mut offset = [cos * x + sin * y, -sin * x + cos * y];
    if let Some(inverse) = edit.perspective.inverse(raw.width, raw.height) {
        let mapped = inverse * glam::DVec3::new(f64::from(offset[0] / width), f64::from(offset[1] / height), 1.0);
        ensure!(mapped.z.abs() >= 1e-6, "Choose a point inside the photo.");
        offset = [(mapped.x / mapped.z) as f32 * width, (mapped.y / mapped.z) as f32 * height];
    }
    let mut point = [center[0] + offset[0] - 0.5, center[1] + offset[1] - 0.5];
    if edit.lens_corrections & DISTORTION != 0
        && let Some(profile) = raw
            .color
            .lens
            .filter(|profile| profile.distortion.is_some())
    {
        point = LensWarp::new(profile, raw.width, raw.height).undistorted_source(point, center);
    }
    ensure!(
        (-0.5..width - 0.5).contains(&point[0]) && (-0.5..height - 0.5).contains(&point[1]),
        "Choose a point inside the photo."
    );

    let mut total = [0.0; 3];
    let mut count = 0;
    let [cx, cy] = point.map(|v| v.round() as i32);
    for y in (cy - 5).max(0)..=(cy + 5).min(raw.height as i32 - 1) {
        for x in (cx - 5).max(0)..=(cx + 5).min(raw.width as i32 - 1) {
            let [r, g, b, _] =
                raw.rgba[y as usize * raw.width as usize + x as usize].map(|v| v.to_f64());
            let peak = r.max(g).max(b);
            if (0.003..0.98).contains(&peak) && [r, g, b].iter().all(|v| v.is_finite()) {
                for (sum, value) in total.iter_mut().zip([r, g, b]) {
                    *sum += value;
                }
                count += 1;
            }
        }
    }
    ensure!(count >= 12, "Choose a neutral area with visible detail.");
    let sample = total.map(|value| value / f64::from(count));
    let base = raw.color.white_balance;
    let Some(picked) = pick_white_balance(sample, base) else {
        anyhow::bail!("Choose a neutral area with visible detail.");
    };
    let temperature = (1e6 / base.temperature - 1e6 / picked.temperature) / MIRED_PER_RELATIVE_UNIT;
    let tint = (picked.tint - base.tint) / TINT_PER_RELATIVE_UNIT;
    Ok([temperature, tint].map(|value| value.clamp(-100.0, 100.0) as f32))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_pick_white_balance(
    raw: *const RawFrame,
    u: f32,
    v: f32,
    edit: *const f32,
    edit_length: usize,
    result: *mut [f32; 2],
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !raw.is_null() && !edit.is_null() && !result.is_null() && Edit::accepts_length(edit_length),
            "Invalid RAW sample."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_length) }?;
        unsafe { *result = balance_at(&*raw, [u, v], edit)? };
        Ok(0)
    })
}
