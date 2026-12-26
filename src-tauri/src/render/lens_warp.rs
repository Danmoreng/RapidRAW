// Lensfun normalization and automatic border crop used by the RapidRAW warp.
pub(crate) fn normalize_distortion<const N: usize>(
    c: &[f64; 7],
    radial_scale: f64,
    amount: f64,
) -> ([f64; N], f64) {
    (
        std::array::from_fn(|i| c[i + 1] / c[0] * amount),
        radial_scale / c[0],
    )
}

pub(crate) fn radial_polynomial<const N: usize>(r: f64, terms: [f64; N]) -> f64 {
    1.0 + r * terms.into_iter().rev().fold(0.0, |sum, k| k + r * sum)
}

pub(crate) const RADIAL_PEAK_REACH: f64 = 8.0;

pub(crate) fn auto_crop_scale(
    cx: f64,
    cy: f64,
    radial_peak: f64,
    can_zoom_out: bool,
    radial_factor: impl Fn(f64) -> f64,
) -> f32 {
    const RADIUS_STEPS: usize = 512;
    const REACH_STEPS: usize = RADIUS_STEPS * RADIAL_PEAK_REACH as usize;
    const BORDER_SAMPLES: usize = 64;

    let half_diagonal = cx.hypot(cy);
    let mut furthest = 0.0f64;
    let steps = if can_zoom_out {
        REACH_STEPS
    } else {
        RADIUS_STEPS
    };
    let reach: Vec<(f64, f64)> = (0..=steps)
        .map(|i| {
            let radius = half_diagonal * i as f64 / RADIUS_STEPS as f64;
            furthest = furthest.max(radius * radial_factor(radius));
            (radius, furthest)
        })
        .collect();

    let smallest = match can_zoom_out {
        true => 1.0 / RADIAL_PEAK_REACH,
        false => 1.0,
    };
    let shortest = cx.min(cy);
    let scale = (0..=BORDER_SAMPLES)
        .filter_map(|j| {
            let border = shortest + (half_diagonal - shortest) * j as f64 / BORDER_SAMPLES as f64;
            let i = reach.partition_point(|&(_, source)| source < border);
            let ((r0, s0), (r1, s1)) = (*reach.get(i.checked_sub(1)?)?, *reach.get(i)?);
            Some(border / (r0 + (border - s0) / (s1 - s0) * (r1 - r0)))
        })
        .fold((half_diagonal / radial_peak).max(smallest), f64::max);

    if can_zoom_out || scale > 1.0 {
        (scale * 1.002) as f32
    } else {
        1.0
    }
}
