const MONOCHROME_MIX_EV: f32 = 2.0;

fn monochrome_mix(color: vec3f, weights: vec3f, mix_offsets: array<f32, 8>) -> vec3f {
    let safe_color = max(color, vec3f(0.0));
    var gray = max(dot(safe_color, weights), 0.0);
    let hsv = working_to_hsv(safe_color);
    let chroma = hsv.y * hsv.z;
    let chroma_gate = smoothstep(0.05, 0.4, hsv.y) * smoothstep(0.0, 0.1, chroma);
    if chroma_gate <= 0.0 {
        return vec3f(gray);
    }

    var total_influence = 0.0;
    var total_mix = 0.0;
    for (var i = 0u; i < 8u; i += 1u) {
        let range = HSL_RANGES[i];
        let influence = get_raw_hsl_influence(hsv.x, range.center, range.width);
        total_influence += influence;
        total_mix += influence * mix_offsets[i];
    }
    if total_influence > 0.0 {
        gray *= exp2(total_mix / total_influence * chroma_gate * MONOCHROME_MIX_EV);
    }
    return vec3f(gray);
}

fn monochrome_tone(gray_linear: f32, shadow_ab: vec2f, highlight_ab: vec2f, balance: f32) -> vec3f {
    let lightness = pow(gray_linear, 1.0 / 3.0);
    let highlight_weight = smoothstep(0.2, 0.8, lightness + 0.4 * balance);
    let envelope = smoothstep(0.0, 0.3, lightness) * (1.0 - 0.6 * smoothstep(0.8, 1.0, lightness));
    let ab = mix(shadow_ab, highlight_ab, highlight_weight) * envelope;
    return oklab_to_working(vec3f(lightness, ab));
}
