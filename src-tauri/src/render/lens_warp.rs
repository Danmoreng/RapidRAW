// Lensfun normalization and automatic border crop used by the RapidRAW warp.
pub(crate) fn normalize_distortion(
    c: &[f64; 5],
    radial_scale: f64,
    amount: f64,
) -> ([f64; 4], f64) {
    (
        [c[1], c[2], c[3], c[4]].map(|k| k / c[0] * amount),
        radial_scale / c[0],
    )
}

pub(crate) fn radial_polynomial(r: f64, [k1, k2, k3, k4]: [f64; 4]) -> f64 {
    1.0 + r * (k1 + r * (k2 + r * (k3 + r * k4)))
}

pub(crate) fn auto_crop_scale(cx: f64, cy: f64, radial_factor: impl Fn(f64) -> f64) -> f32 {
    const RADIUS_STEPS: usize = 512;
    const BORDER_SAMPLES: usize = 64;

    let half_diagonal = cx.hypot(cy);
    let mut furthest = 0.0f64;
    let reach: Vec<(f64, f64)> = (0..=RADIUS_STEPS)
        .map(|i| {
            let radius = half_diagonal * i as f64 / RADIUS_STEPS as f64;
            furthest = furthest.max(radius * radial_factor(radius));
            (radius, furthest)
        })
        .collect();

    let shortest = cx.min(cy);
    let scale = (0..=BORDER_SAMPLES)
        .filter_map(|j| {
            let border = shortest + (half_diagonal - shortest) * j as f64 / BORDER_SAMPLES as f64;
            let i = reach.partition_point(|&(_, source)| source < border);
            let ((r0, s0), (r1, s1)) = (*reach.get(i.checked_sub(1)?)?, *reach.get(i)?);
            Some(border / (r0 + (border - s0) / (s1 - s0) * (r1 - r0)))
        })
        .fold(1.0f64, f64::max);

    if scale > 1.0 {
        (scale * 1.002) as f32
    } else {
        1.0
    }
}
