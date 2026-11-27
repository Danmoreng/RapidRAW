struct ColorGradeSettings {
    tint_a: f32,
    tint_b: f32,
    luminance: f32,
    _pad: f32,
}

const CG_SLOPE_STEP: f32 = 0.05;
const CG_SLOPE_MIN: f32 = 0.75;
const CG_SLOPE_MAX: f32 = 1.5;
const CG_FEATHER_MIN: f32 = 0.06;
const CG_FEATHER_RANGE: f32 = 0.24;
const CG_LUMINANCE_FEATHER_MIN: f32 = 0.12;
const CG_BALANCE_SHIFT: f32 = 0.4;

fn signed_cbrt(x: f32) -> f32 {
    return select(0.0, sign(x) * pow(abs(x), 1.0 / 3.0), abs(x) > 1.0e-12);
}

fn working_to_oklab(c: vec3<f32>) -> vec3<f32> {
    let lms = WORKING_TO_OKLAB_LMS * c;
    let l = signed_cbrt(lms.x);
    let m = signed_cbrt(lms.y);
    let s = signed_cbrt(lms.z);
    return vec3<f32>(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

fn oklab_to_working(lab: vec3<f32>) -> vec3<f32> {
    let l_ = lab.x + 0.3963377774 * lab.y + 0.2158037573 * lab.z;
    let m_ = lab.x - 0.1055613458 * lab.y - 0.0638541728 * lab.z;
    let s_ = lab.x - 0.0894841775 * lab.y - 1.2914855480 * lab.z;
    return OKLAB_LMS_TO_WORKING * vec3<f32>(l_ * l_ * l_, m_ * m_ * m_, s_ * s_ * s_);
}

fn color_grade_regions(lightness: f32, feather: f32, balance: f32) -> vec3<f32> {
    let shift = balance * CG_BALANCE_SHIFT;
    let shadow_split = 1.0 / 3.0 - shift;
    let highlight_split = 2.0 / 3.0 - shift;
    let shadow = 1.0 - smoothstep(shadow_split - feather, shadow_split + feather, lightness);
    let highlight = smoothstep(highlight_split - feather, highlight_split + feather, lightness);
    return vec3<f32>(shadow, max(1.0 - shadow - highlight, 0.0), highlight);
}

fn fit_grade_gamut(graded: vec3<f32>, lower_bound: f32) -> vec3<f32> {
    let lowest = min(graded.r, min(graded.g, graded.b));
    if (lowest >= lower_bound) {
        return graded;
    }
    let luma = get_luma(graded);
    if (luma <= lower_bound) {
        return vec3<f32>(max(luma, 0.0));
    }
    return luma + (graded - luma) * ((luma - lower_bound) / (luma - lowest));
}

fn apply_color_grading(color: vec3<f32>, shadows: ColorGradeSettings, midtones: ColorGradeSettings, highlights: ColorGradeSettings, global: ColorGradeSettings, blending: f32, balance: f32) -> vec3<f32> {
    let amount = abs(shadows.tint_a) + abs(shadows.tint_b) + abs(shadows.luminance)
        + abs(midtones.tint_a) + abs(midtones.tint_b) + abs(midtones.luminance)
        + abs(highlights.tint_a) + abs(highlights.tint_b) + abs(highlights.luminance)
        + abs(global.tint_a) + abs(global.tint_b) + abs(global.luminance);
    if (amount == 0.0) {
        return color;
    }

    let scene_lightness = signed_cbrt(get_luma(max(color, vec3<f32>(0.0))));
    let lower = display_lightness(scene_lightness - CG_SLOPE_STEP);
    let upper = display_lightness(scene_lightness + CG_SLOPE_STEP);
    let lightness = 0.5 * (lower + upper);
    let slope = clamp((upper - lower) / (2.0 * CG_SLOPE_STEP), CG_SLOPE_MIN, CG_SLOPE_MAX);

    let feather = CG_FEATHER_MIN + CG_FEATHER_RANGE * blending;
    let tint_regions = color_grade_regions(lightness, feather, balance);
    let luminance_regions = color_grade_regions(lightness, max(feather, CG_LUMINANCE_FEATHER_MIN), balance);

    let tint = vec2<f32>(shadows.tint_a, shadows.tint_b) * tint_regions.x
        + vec2<f32>(midtones.tint_a, midtones.tint_b) * tint_regions.y
        + vec2<f32>(highlights.tint_a, highlights.tint_b) * tint_regions.z
        + vec2<f32>(global.tint_a, global.tint_b);
    let luminance = shadows.luminance * luminance_regions.x
        + midtones.luminance * luminance_regions.y
        + highlights.luminance * luminance_regions.z
        + global.luminance;

    let lab = working_to_oklab(color);
    let graded = oklab_to_working(vec3<f32>(max(lab.x + luminance / slope, 0.0), lab.yz + tint / slope));
    return fit_grade_gamut(graded, min(min(color.r, min(color.g, color.b)), 0.0));
}
