use std::ffi::c_int;

use anyhow::{Context, Result, ensure};

use crate::decode::white_balance::{
    MIRED_PER_RELATIVE_UNIT, TINT_PER_RELATIVE_UNIT, pick_white_balance,
};
use crate::raw::{RawFrame, ffi_result};
use crate::recipe::Edit;
use crate::source_coordinates::SourceCoordinates;

fn balance_at(raw: &RawFrame, uv: [f32; 2], edit: Edit) -> Result<[f32; 2]> {
    ensure!(
        uv.into_iter().all(|v| (0.0..=1.0).contains(&v)),
        "Choose a point on the developed photo."
    );
    let point = SourceCoordinates::new(raw.width, raw.height, edit, raw.color.lens)
        .pixel_at(uv)
        .context("Choose a point inside the photo.")?;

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
            !raw.is_null()
                && !edit.is_null()
                && !result.is_null()
                && Edit::accepts_length(edit_length),
            "Invalid RAW sample."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_length) }?;
        unsafe { *result = balance_at(&*raw, [u, v], edit)? };
        Ok(0)
    })
}
