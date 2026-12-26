fn luma_nr_sigma(amount: f32) -> f32 {
    return 0.002 + 0.06 * pow(amount, 1.3);
}

fn sharpen_core(d: f32, t: f32) -> f32 {
    return d * d * d / (d * d + t * t);
}

fn sharpen_luma(l: f32, lo: f32, hi: f32, detail: f32, amount: f32, shadow_floor: f32, boost: f32) -> f32 {
    let tapered = detail / (1.0 + abs(detail) * 12.0);
    let delta = tapered * amount * 5.2 / (1.0 + 0.4 * max(amount - 1.0, 0.0));
    let range = hi - lo;
    let up_room = (hi - l + range * 0.15 + 0.004) * 0.7;
    let down_room = (l - lo + range * 0.05 + 0.002) * 0.7;
    let up = max(delta, 0.0);
    let down = max(-delta, 0.0) * 0.7;
    let l_new = l + up * up_room / (up_room + up) - down * down_room / (down_room + down) + boost;
    let protection = smoothstep(0.0, shadow_floor, l) * (1.0 - smoothstep(0.92, 1.0, l));
    return max(mix(l, l_new, protection), 0.0);
}
