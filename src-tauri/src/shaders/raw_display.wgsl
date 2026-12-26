fn rgb_to_hsv(c: vec3<f32>) -> vec3<f32> {
    let c_max = max(c.r, max(c.g, c.b));
    let c_min = min(c.r, min(c.g, c.b));
    let delta = c_max - c_min;
    var h: f32 = 0.0;
    if (delta > 0.0) {
        if (c_max == c.r) { h = 60.0 * (((c.g - c.b) / delta) % 6.0); }
        else if (c_max == c.g) { h = 60.0 * (((c.b - c.r) / delta) + 2.0); }
        else { h = 60.0 * (((c.r - c.g) / delta) + 4.0); }
    }
    if (h < 0.0) { h += 360.0; }
    let s = select(0.0, delta / c_max, c_max > 0.0);
    return vec3<f32>(h, s, c_max);
}

fn hsv_to_rgb(c: vec3<f32>) -> vec3<f32> {
    let h = c.x; let s = c.y; let v = c.z;
    let C = v * s;
    let X = C * (1.0 - abs((h / 60.0) % 2.0 - 1.0));
    let m = v - C;
    var rgb_prime: vec3<f32>;
    if (h < 60.0) { rgb_prime = vec3<f32>(C, X, 0.0); }
    else if (h < 120.0) { rgb_prime = vec3<f32>(X, C, 0.0); }
    else if (h < 180.0) { rgb_prime = vec3<f32>(0.0, C, X); }
    else if (h < 240.0) { rgb_prime = vec3<f32>(0.0, X, C); }
    else if (h < 300.0) { rgb_prime = vec3<f32>(X, 0.0, C); }
    else { rgb_prime = vec3<f32>(C, 0.0, X); }
    return rgb_prime + vec3<f32>(m, m, m);
}

fn agx_sigmoid(x: f32, power: f32) -> f32 {
    return x / pow(1.0 + pow(x, power), 1.0 / power);
}

fn agx_curve(x: f32) -> f32 {
    let is_toe = x < AGX_PIVOT_X;
    let scale = select(AGX_SHOULDER_SCALE, AGX_TOE_SCALE, is_toe);
    let power = select(AGX_SHOULDER_POWER, AGX_TOE_POWER, is_toe);
    return clamp(scale * agx_sigmoid(AGX_SLOPE * (x - AGX_PIVOT_X) / scale, power) + AGX_PIVOT_Y, 0.0, 1.0);
}

fn agx_gamut_luminance(c: vec3<f32>) -> f32 {
    let opponent = max(c.r, max(c.g, c.b)) - c;
    return max(opponent.r, max(opponent.g, opponent.b)) - dot(opponent, AGX_GAMUT_LUMA) + dot(c, AGX_GAMUT_LUMA);
}

fn agx_compress_gamut(c: vec3<f32>) -> vec3<f32> {
    let lifted = c + max(-min(c.r, min(c.g, c.b)), 0.0);
    let target_luminance = agx_gamut_luminance(c);
    let luminance = agx_gamut_luminance(lifted);
    if (luminance > target_luminance && luminance > AGX_EPSILON) {
        return lifted * (target_luminance / luminance);
    }
    return lifted;
}

fn hdr_soft_clip(v: vec3<f32>, peak: f32) -> vec3<f32> {
    let start = HDR_SOFT_CLIP_START * peak;
    let span = peak - start;
    return select(start + span * (1.0 - exp((start - v) / span)), v, v <= vec3<f32>(start));
}

fn agx_display_linear(x: vec3<f32>, headroom: f32) -> vec3<f32> {
    let curved = vec3<f32>(agx_curve(x.r), agx_curve(x.g), agx_curve(x.b));
    let display = pow(curved, vec3<f32>(AGX_GAMMA));
    if (headroom <= 1.0) {
        return display;
    }
    let extended = AGX_HDR_KNEE_LINEAR * exp2((x - AGX_HDR_KNEE_X) * AGX_RANGE_EV);
    return select(hdr_soft_clip(extended, headroom), display, x <= vec3<f32>(AGX_HDR_KNEE_X));
}

fn agx_tonemap(c: vec3<f32>, headroom: f32) -> vec3<f32> {
    let hue = rgb_to_hsv(c).x;
    let exposure = log2(max(c / AGX_SCENE_GREY, vec3<f32>(AGX_EPSILON)));
    let x = clamp((exposure - AGX_BLACK_EV) / AGX_RANGE_EV, vec3<f32>(0.0), vec3<f32>(AGX_HDR_MAX_X));
    var hsv = rgb_to_hsv(agx_display_linear(x, headroom));
    let shift = (hsv.x - hue) / 360.0;
    hsv.x = (hue + (1.0 - AGX_HUE_PRESERVATION) * (shift - round(shift)) * 360.0 + 360.0) % 360.0;
    return hsv_to_rgb(hsv);
}

fn agx_working_linear(color_in: vec3<f32>, headroom: f32) -> vec3<f32> {
    let rendering = AGX_WORKING_TO_RENDERING * agx_compress_gamut(color_in);
    return AGX_RENDERING_TO_WORKING * agx_tonemap(rendering, headroom);
}
fn basic_raw_curve(c: vec3f) -> vec3f {
    var srgb_emulated = linear_to_srgb(c);
    srgb_emulated = pow(srgb_emulated, vec3f(1.0 / BASIC_BRIGHTNESS_GAMMA));
    let contrast_curve = srgb_emulated * srgb_emulated * (3.0 - 2.0 * srgb_emulated);
    return mix(srgb_emulated, contrast_curve, BASIC_CONTRAST_MIX);
}

struct CameraMatchSettings {
    matrix: mat3x3<f32>,
    curve: array<vec4<f32>, 4>,
    enabled: u32,
    white_level: f32,
    hdr_knee_scene: f32,
    hdr_knee_linear: f32,
}

fn agx_full_transform(color_in: vec3<f32>, headroom: f32) -> vec3<f32> {
    return linear_to_srgb_extended(min(agx_working_linear(color_in, headroom), vec3<f32>(headroom)));
}

fn camera_is_grey(m: mat3x3<f32>) -> bool {
    return all(m[0] == m[0].xxx) && all(m[1] == m[1].xxx) && all(m[2] == m[2].xxx);
}

fn camera_knot(index: i32) -> f32 {
    let knot = u32(clamp(index, 0, CAMERA_LAST_KNOT));
    return camera_curve_value(knot);
}

fn camera_tone(scene: f32) -> f32 {
    let position = clamp(log2(max(scene, CAMERA_MIN_SCENE)) - CAMERA_FIRST_KNOT_EV, 0.0, f32(CAMERA_LAST_KNOT));
    let index = min(i32(position), CAMERA_LAST_KNOT - 1);
    let t = position - f32(index);
    let s = 1.0 - t;
    return (s * s * s * camera_knot(index - 1)
          + (t * t * (3.0 * t - 6.0) + 4.0) * camera_knot(index)
          + (s * s * (3.0 * s - 6.0) + 4.0) * camera_knot(index + 1)
          + t * t * t * camera_knot(index + 2)) / 6.0;
}

fn camera_transform(scene: vec3<f32>, look: CameraMatchSettings, agx: bool, headroom: f32) -> vec3<f32> {
    var c = scene;
    if (!camera_is_grey(look.matrix)) {
        c = look.matrix * scene;
    }
    if (agx) {
        return agx_full_transform(c, headroom);
    }
    let display = vec3<f32>(camera_tone(c.r), camera_tone(c.g), camera_tone(c.b));
    if (headroom <= 1.0) {
        return display;
    }
    let knee = look.hdr_knee_scene;
    let extended = hdr_soft_clip(c * (look.hdr_knee_linear / knee), headroom);
    return select(linear_to_srgb_extended(extended), display, c <= vec3<f32>(knee));
}
