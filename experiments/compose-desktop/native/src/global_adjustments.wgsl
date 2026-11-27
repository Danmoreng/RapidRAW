// Brightness and vibrance adapt apply_filmic_exposure and apply_creative_color
// from src-tauri/src/shaders/shader.wgsl to the Compose SDR renderer.
fn filmic_brightness(color: vec3f, amount: f32, weights: vec3f) -> vec3f {
    if amount == 0.0 { return color; }
    let luma = dot(color, weights);
    let level = abs(luma);
    if level < 0.00001 { return color; }
    let k = exp2(-1.2 * amount);
    var shaped = 1.0 + (level - 1.0) * k;
    if level <= 1.0 {
        shaped = level / (level + (1.0 - level) * k);
    }
    let chroma = color - vec3f(luma);
    let exponent = mix(0.95, 0.65, clamp(shaped, 0.0, 2.0) * 0.5);
    let rolloff = clamp((1.05 - shaped) / max(1.05 - luma, 0.0001), 0.0, 1.0);
    let chroma_scale = pow(shaped / level, exponent) * mix(1.0, rolloff, abs(amount));
    return vec3f(sign(luma) * shaped) + chroma * chroma_scale;
}

fn apply_vibrance(color: vec3f, amount: f32, weights: vec3f, srgb: bool) -> vec3f {
    if amount == 0.0 { return color; }
    let rgb = max(select(WORKING_TO_SRGB * color, color, srgb), vec3f(0.0));
    let hsv = rgb_to_hsv(linear_to_srgb_extended(rgb));
    let hue_distance = abs(hsv.x - 25.0);
    let skin = 1.0 - smoothstep(12.0, 38.0, min(hue_distance, 360.0 - hue_distance));
    let boost = pow(max(0.0, 1.0 - hsv.y), 1.25) * mix(1.0, 0.5, skin) * 1.5;
    let desaturate = smoothstep(0.05, 0.75, hsv.y);
    let luma = dot(color, weights);
    return mix(vec3f(luma), color, max(0.0, 1.0 + amount * select(desaturate, boost, amount > 0.0)));
}

const DETAIL_TAPS = array(
    vec2f(1.0, 0.0), vec2f(-1.0, 0.0), vec2f(0.0, 1.0), vec2f(0.0, -1.0),
    vec2f(0.707, 0.707), vec2f(-0.707, 0.707), vec2f(0.707, -0.707), vec2f(-0.707, -0.707),
);

fn presence_sample(uv: vec2f, raw: bool) -> vec4f {
    let edge = vec2f(0.5) / settings.image;
    let pixel = sample_source(clamp(uv, edge, 1.0 - edge));
    return vec4f(max(working_color(pixel.rgb, raw), vec3f(0.0)), pixel.a);
}

fn detail_band(uv: vec2f, radius: f32, center: f32, raw: bool) -> f32 {
    var local = center * 2.0;
    var samples = 2.0;
    for (var i = 0u; i < 8u; i += 1u) {
        let tap = presence_sample(uv + DETAIL_TAPS[i] * radius / settings.image, raw);
        let luminance = log2(max(dot(tap.rgb, LUMA_COEFF), 0.00001));
        let weight = tap.a * exp2(-1.5 * abs(luminance - center));
        local += luminance * weight;
        samples += weight;
    }
    return clamp(center - local / samples, -0.75, 0.75);
}

fn apply_local_contrast(color: vec3f, uv: vec2f, raw: bool) -> vec3f {
    let clarity = settings.presence.x;
    let structure = settings.presence.y;
    if clarity == 0.0 && structure == 0.0 { return color; }
    let luma = max(dot(color, LUMA_COEFF), 0.00001);
    let center = log2(luma);
    let size = max(settings.image.x, settings.image.y);
    let noise_gate = smoothstep(0.002, 0.02, luma * exp2(settings.balance.w));
    var stops = 0.0;
    if clarity != 0.0 {
        let midtones = 1.0 - smoothstep(0.30, 1.10, luma * exp2(settings.balance.w));
        let broad = detail_band(uv, max(5.0, size * 0.004), center, raw);
        stops += 1.45 * clarity * broad * midtones;
    }
    if structure != 0.0 {
        let fine = detail_band(uv, max(1.0, size * 0.00045), center, raw);
        stops += 1.15 * structure * fine;
    }
    return color * exp2(noise_gate * clamp(stops, -0.65, 0.65));
}

fn apply_haze(color: vec3f, uv: vec2f, raw: bool) -> vec3f {
    let amount = settings.presence.z;
    if amount == 0.0 { return color; }
    let air = settings.airlight.rgb;
    let n = max(color, vec3f(0.0)) / air;
    var darkest = min(n.r, min(n.g, n.b));
    let radius = max(settings.image.x, settings.image.y) * 0.0025;
    for (var i = 0u; i < 4u; i += 1u) {
        let tap = presence_sample(uv + DETAIL_TAPS[i] * radius / settings.image, raw);
        let normalized = tap.rgb / air;
        let low = min(normalized.r, min(normalized.g, normalized.b));
        darkest = min(darkest, select(darkest, low, tap.a > 0.0));
    }
    let veil = clamp(darkest, 0.0, 1.0);
    if amount < 0.0 {
        return mix(color, air, -amount * mix(0.16, 0.36, veil));
    }
    let highlight = smoothstep(0.78, 1.15, max(n.r, max(n.g, n.b)));
    let strength = amount * (2.0 - amount);
    let transmission = max(0.46, 1.0 - 0.65 * strength * veil * (1.0 - highlight));
    return max(color + (1.0 / transmission - 1.0) * min(color - air, vec3f(0.0)), vec3f(0.0));
}
