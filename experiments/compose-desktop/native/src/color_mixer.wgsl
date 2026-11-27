// Adapted from apply_hsl_panel and HSL_RANGES in src-tauri/src/shaders/shader.wgsl.
const MIXER_RANGES = array(
    vec2f(358.0, 35.0), vec2f(25.0, 45.0), vec2f(60.0, 40.0), vec2f(115.0, 90.0),
    vec2f(180.0, 60.0), vec2f(225.0, 60.0), vec2f(280.0, 55.0), vec2f(330.0, 50.0),
);

fn mix_working_color(color: vec3f, offsets: array<vec4f, 8>) -> vec3f {
    let safe = max(color, vec3f(0.0));
    if abs(safe.r - safe.g) < 0.001 && abs(safe.g - safe.b) < 0.001 {
        return color;
    }
    let rgb = WORKING_TO_SRGB * safe;
    let hsv = rgb_to_hsv(sign(rgb) * linear_to_srgb_extended(abs(rgb)));
    let hue = hsv.x;
    let saturation = smoothstep(0.05, 0.20, hsv.y);
    let luminance = smoothstep(0.0, 1.0, hsv.y);
    var weight = 0.0;
    var shift = vec3f(0.0);
    for (var i = 0u; i < 8u; i += 1u) {
        let range = MIXER_RANGES[i];
        let distance = abs(hue - range.x);
        let falloff = min(distance, 360.0 - distance) / (range.y * 0.5);
        let influence = exp(-1.5 * falloff * falloff);
        weight += influence;
        shift += offsets[i].xyz * influence;
    }
    shift = shift / weight * vec3f(200.0 * saturation, saturation, luminance);
    let target_luma = dot(safe, LUMA_COEFF) * (1.0 + shift.z);
    let new_sat = clamp(hsv.y * (1.0 + shift.y), 0.0, max(hsv.y, 1.0));
    if new_sat < 0.0001 {
        return vec3f(target_luma);
    }
    let encoded = hsv_to_rgb(vec3f((hue + shift.x + 360.0) % 360.0, new_sat, hsv.z));
    let adjusted = SRGB_TO_WORKING * (sign(encoded) * srgb_to_linear(abs(encoded)));
    let luma = dot(adjusted, LUMA_COEFF);
    if luma < 0.0001 {
        return vec3f(max(0.0, target_luma));
    }
    return adjusted * (target_luma / luma);
}
