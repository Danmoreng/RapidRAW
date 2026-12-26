struct Parameters {
    viewport: vec2f,
    image: vec2f,
    tone: vec4f, // exposure, contrast, highlights, shadows
    view: vec4f, // zoom, pan x/y, angle
    crop: vec4f,
    balance: vec4f, // Bradford log gains, base exposure
    flags: vec4f, // source mode, grid, display transform, RAW profile
    draft_crop: vec4f,
    finish: vec4f, // blacks, saturation, clipping warning, mixer active
    detail: vec4f, // sharpening, luma noise reduction, clockwise quarter-turns, curves active
    compare: vec4f, // split position, pane x offset, horizontal divider flag, pane y offset
    horizon: vec4f, // normalized line endpoints, or brush center and radius
    tone_extra: vec4f, // whites, brightness, vibrance, modal scrim opacity
    presence: vec4f, // clarity, structure, dehaze
    airlight: vec4f, // estimated scene airlight in working RGB
    detail_options: vec4f, // color noise reduction, sharpening threshold, focused pane, brush cursor
    lens_scales: vec4f, // correction flags, distortion scale, TCA scale, vignette scale
    lens_distortion: vec4f,
    lens_red: vec4f, // red TCA coefficients, automatic border crop
    lens_blue: vec4f,
    lens_vignette: vec4f, // profile coefficients and correction strength
    mixer: array<vec4f, 8>,
    curve_table: array<vec4f, CURVE_SAMPLES>,
    perspective_inverse: array<vec4f, 3>,
    perspective_guides: array<vec4f, 4>,
    perspective_kinds: vec4f,
    grading: array<ColorGradeSettings, 4>,
    grading_controls: vec4f, // blending, balance
    monochrome_weights: vec4f, // channel weights, enabled
    monochrome_mix: array<vec4f, 2>,
    monochrome_tint: vec4f, // shadow ab, highlight ab
    monochrome_controls: vec4f, // toning balance
    lut_min_strength: vec4f, // domain minimum and normalized strength
    lut_scale_mode: vec4f, // inverse domain range and scene-referred flag
    local_options: vec4f, // mask count, 1-based overlay layer, mask guide, 1-based scope mask layer
    local_layers: array<vec4f, 16>, // tone and color settings in pairs
    local_ranges: array<vec4f, 16>, // color and luminance sample UV, tolerance, enabled
    chromatic_correction: vec4f, // red/cyan and blue/yellow shifts, purple and green defringe strengths
    camera_match: CameraMatchSettings,
}

@group(0) @binding(0) var<uniform> settings: Parameters;
@group(0) @binding(1) var photo: texture_2d<f32>;
@group(0) @binding(2) var photo_sampler: sampler;
@group(0) @binding(3) var monitor_lut: texture_3d<f32>;
@group(0) @binding(4) var original_photo: texture_2d<f32>;
const HISTOGRAM_BINS: u32 = 128u;
const HISTOGRAM_SIDE: u32 = 128u;
@group(1) @binding(0) var creative_lut: texture_3d<f32>;
@group(1) @binding(1) var local_masks: texture_2d_array<f32>;
@group(2) @binding(0) var<storage, read_write> histogram: array<atomic<u32>, 387>;
@group(2) @binding(1) var<storage, read_write> scope_pixels: array<vec2u>;

struct VertexOutput {
    @builtin(position) position: vec4f,
    @location(0) uv: vec2f,
}

@vertex
fn vertex_main(@builtin(vertex_index) index: u32) -> VertexOutput {
    let corners = array(vec2f(-1.0, -1.0), vec2f(3.0, -1.0), vec2f(-1.0, 3.0));
    let point = corners[index];
    return VertexOutput(vec4f(point, 0.0, 1.0), point * vec2f(0.5, -0.5) + 0.5);
}

fn test_pattern(uv: vec2f) -> vec3f {
    let colors = array(
        vec3f(0.32, 0.035, 0.025), vec3f(0.38, 0.22, 0.035),
        vec3f(0.045, 0.20, 0.08), vec3f(0.02, 0.19, 0.24),
        vec3f(0.04, 0.07, 0.32), vec3f(0.25, 0.07, 0.23),
    );
    let column = min(u32(uv.x * 6.0), 5u);
    if uv.y < 0.35 { return colors[column]; }
    if uv.y > 0.72 { return vec3f(floor(uv.x * 12.0) / 12.0); }
    return vec3f(pow(uv.x, 2.0));
}

fn adjust_linear(input: vec3f) -> vec3f {
    let gains = exp(settings.balance.xyz);
    let white = WB_LMS_TO_RGB * (gains * (WB_RGB_TO_LMS * vec3f(1.0)));
    var color = WB_LMS_TO_RGB * (gains * (WB_RGB_TO_LMS * input)) / max(dot(white, LUMA_COEFF), 0.00001);
    color *= exp2(settings.tone.x + settings.balance.w);
    let luma = max(dot(color, LUMA_COEFF), 0.00001);
    let level = log2(luma / 0.18);
    let contrast = 0.6 * settings.tone.y * clamp(level, -6.0, 4.0);
    let highlight = 1.5 * settings.tone.z * smoothstep(0.0, 4.0, level);
    let shadow = 1.5 * settings.tone.w * smoothstep(0.0, 5.0, -level);
    color *= exp2(contrast + highlight + shadow);
    if settings.tone_extra.x != 0.0 {
        color *= exp2(1.35 * settings.tone_extra.x * smoothstep(0.20, 3.4, level));
    }
    return color;
}

fn working_color(rgb: vec3f, raw: bool) -> vec3f {
    return select(SRGB_TO_WORKING * rgb, rgb, raw);
}

fn sample_profile_source(uv: vec2f) -> vec4f {
    let flags = u32(settings.lens_scales.x);
    if flags == 0u {
        return textureSampleLevel(photo, photo_sampler, uv, 0.0);
    }

    // Lensfun positions use pixel centers at integer coordinates, as in tf_warp.
    let center = settings.image * 0.5;
    var offset = uv * settings.image - 0.5 - center;
    if (flags & 1u) != 0u {
        offset /= settings.lens_red.w;
        offset *= lens_distortion_factor(length(offset) * settings.lens_scales.y, settings.lens_distortion, vec2f(0.0));
    }
    let point = center + offset;
    let base = (point + 0.5) / settings.image;
    var pixel = textureSampleLevel(photo, photo_sampler, base, 0.0);
    if (flags & 2u) != 0u {
        let radius = length(offset) * settings.lens_scales.z;
        let red = (center + offset * lens_tca_factor(radius, settings.lens_red.xyz) + 0.5) / settings.image;
        let blue = (center + offset * lens_tca_factor(radius, settings.lens_blue.xyz) + 0.5) / settings.image;
        pixel.r = textureSampleLevel(photo, photo_sampler, red, 0.0).r;
        pixel.b = textureSampleLevel(photo, photo_sampler, blue, 0.0).b;
    } else if any(point < vec2f(0.0)) || any(point >= settings.image - 1.0) {
        return vec4f(0.0, 0.0, 0.0, 1.0);
    }
    if (flags & 4u) != 0u {
        let r = length(offset) * settings.lens_scales.w;
        let falloff = lens_vignette_falloff(r * r, settings.lens_vignette.xyz);
        if falloff > 1e-6 {
            let amount = settings.lens_vignette.w;
            if amount == 1.0 {
                pixel = vec4f(pixel.rgb / falloff, pixel.a);
            } else {
                let gain = max(0.0, 1.0 + (1.0 / falloff - 1.0) * amount);
                pixel = vec4f(pixel.rgb * gain, pixel.a);
            }
        }
    }
    return pixel;
}

fn sample_source(uv: vec2f) -> vec4f {
    let pixel = sample_profile_source(uv);
    let shifts = settings.chromatic_correction.xy;
    if all(shifts == vec2f(0.0)) || settings.flags.x == 5.0 || pixel.a <= 0.0 {
        return pixel;
    }
    // Port the original RapidRAW radial shifts in linear sRGB. Our source is
    // already sampled at fractional coordinates, so retain bilinear filtering.
    let from_center = uv - (vec2f(0.5) + 0.5 / settings.image);
    let raw = settings.flags.x == 3.0;
    var rgb = select(pixel.rgb, WORKING_TO_SRGB * pixel.rgb, raw);
    if shifts.x != 0.0 {
        let red = sample_profile_source(uv - from_center * shifts.x);
        rgb.r = select(red.r, (WORKING_TO_SRGB * red.rgb).r, raw);
    }
    if shifts.y != 0.0 {
        let blue = sample_profile_source(uv - from_center * shifts.y);
        rgb.b = select(blue.b, (WORKING_TO_SRGB * blue.rgb).b, raw);
    }
    return vec4f(select(rgb, SRGB_TO_WORKING * rgb, raw), pixel.a);
}

fn fringe_chroma(rgb: vec3f, hue_range: vec2f) -> vec2f {
    let normal = rgb / max(rgb.r + rgb.g + rgb.b, 0.025);
    let imbalance = abs(normal.r - normal.b);
    let opponent = (normal.r + normal.b) * 0.5 - normal.g;
    // At higher strengths include violet and cooler green fringes. Keep the
    // original hue limits on the warm side to protect red and yellow details.
    let cool_range = select(vec2f(0.0), hue_range, normal.b > normal.r);
    let hue_penalty = mix(vec2f(0.54, 0.45), vec2f(0.22, 0.26), cool_range);
    return max(vec2f(opponent, -opponent) - hue_penalty * imbalance, vec2f(0.0));
}

fn edge_fringe_chroma(rgb: vec3f) -> vec2f {
    let normal = rgb / max(rgb.r + rgb.g + rgb.b, 0.025);
    let imbalance = abs(normal.r - normal.b);
    let opponent = (normal.r + normal.b) * 0.5 - normal.g;
    let penalty = select(vec2f(0.54, 0.45), vec2f(0.06, 0.15), normal.b > normal.r);
    let purple = smoothstep(0.52, 0.74, normal.r / max(normal.g, 0.001));
    return max(vec2f(opponent, -opponent) - penalty * imbalance, vec2f(0.0)) * vec2f(purple, 1.0);
}

fn color_region_support(center: vec3f, neighbor: vec3f) -> f32 {
    let delta = abs(center - neighbor);
    let largest_delta = max(delta.r, max(delta.g, delta.b));
    let peak = max(center.r, max(center.g, center.b));
    return 1.0 - smoothstep(0.012, 0.055, largest_delta / max(peak, 0.025));
}

fn root_saturation(rgb: vec3f) -> f32 {
    let peak = max(rgb.r, max(rgb.g, rgb.b));
    let floor = min(rgb.r, min(rgb.g, rgb.b));
    return (peak - floor) / max(peak, 0.025);
}

fn defringe(source: vec4f, uv: vec2f, raw: bool) -> vec3f {
    let original = working_color(source.rgb, raw);
    let strength = settings.chromatic_correction.zw;
    if all(strength == vec2f(0.0)) || source.a <= 0.0 {
        return original;
    }
    let rgb = select(source.rgb, WORKING_TO_SRGB * source.rgb, raw);
    let hue_range = smoothstep(vec2f(0.4), vec2f(1.0), strength);
    let broad = smoothstep(vec2f(0.55), vec2f(1.0), strength);
    let root = sqrt(max(rgb, vec3f(0.0)));
    let chroma = fringe_chroma(root, hue_range);
    let edge_chroma = edge_fringe_chroma(root);
    if all(max(strength * chroma, broad * edge_chroma) <= vec2f(0.0)) {
        return original;
    }
    let luma = dot(rgb, SRGB_LUMA_COEFF);
    if luma <= 0.0001 {
        return original;
    }
    let level = sqrt(luma);
    let baseline = exp2(0.5 * settings.balance.w);
    if level * baseline < 0.035 {
        return original;
    }
    let texel = 1.0 / vec2f(textureDimensions(photo));
    let radius = max(5.0 / settings.image, texel);
    let wide = max(10.0 / settings.image, texel);
    let axes = array(vec2f(radius.x, 0.0), vec2f(0.0, radius.y),
        vec2f(wide.x, 0.0), vec2f(0.0, wide.y), wide * 0.707107, wide * vec2f(0.707107, -0.707107));
    let axis_count = select(2u, 6u, any(broad * edge_chroma > vec2f(0.0)));
    // Keep broad-edge support separate. A color that continues in two axes
    // can be a colored surface, even where a diagonal crosses its corner.
    var region_support = vec2f(0.0);
    var narrow = vec4f(rgb, 0.0);
    var wide_edge = vec4f(rgb, 0.0);
    for (var axis = 0u; axis < axis_count; axis += 1u) {
        let offset = axes[axis];
        if any(uv - abs(offset) < 0.5 * texel) || any(uv + abs(offset) > 1.0 - 0.5 * texel) {
            continue;
        }
        let left = sample_source(uv - offset);
        let right = sample_source(uv + offset);
        if min(left.a, right.a) < 0.99 {
            continue;
        }
        let a = select(left.rgb, WORKING_TO_SRGB * left.rgb, raw);
        let b = select(right.rgb, WORKING_TO_SRGB * right.rgb, raw);
        let a_y = dot(a, SRGB_LUMA_COEFF);
        let b_y = dot(b, SRGB_LUMA_COEFF);
        let a_level = sqrt(max(a_y, 0.0));
        let b_level = sqrt(max(b_y, 0.0));
        let high = max(level, max(a_level, b_level));
        let low = min(level, min(a_level, b_level));
        let contrast = (high - low) / max(high, 0.025);
        let edge = smoothstep(0.11, 0.38, contrast);
        let a_root = sqrt(max(a, vec3f(0.0)));
        let b_root = sqrt(max(b, vec3f(0.0)));
        let excess = chroma - max(fringe_chroma(a_root, hue_range), fringe_chroma(b_root, hue_range));
        let isolation = smoothstep(mix(vec2f(0.006), vec2f(0.003), hue_range),
            mix(vec2f(0.050), vec2f(0.028), hue_range), excess);
        let gated = isolation * strength * edge * smoothstep(0.09, 0.22, high * baseline);
        let edge_excess = edge_chroma - max(edge_fringe_chroma(a_root), edge_fringe_chroma(b_root));
        let supported = smoothstep(vec2f(0.0015), vec2f(0.014), edge_excess) * broad
            * smoothstep(0.19, 0.40, contrast) * smoothstep(0.16, 0.35, high * baseline);
        if axis >= 2u && axis < 4u {
            region_support[axis - 2u] = max(color_region_support(root, a_root), color_region_support(root, b_root));
        }
        if a_y + b_y <= 0.0001 {
            continue;
        }
        let reference = a + b;
        let reference_root = sqrt(max(reference, vec3f(0.0)));
        let confidence = 1.0 - smoothstep(0.47, 0.82, root_saturation(reference_root));
        // Normalize the replacement to the original linear luminance.
        let local = reference * (luma / (a_y + b_y));
        let narrow_weight = max(gated.x, gated.y) * confidence;
        if axis < 2u && narrow_weight > narrow.a {
            narrow = vec4f(local, narrow_weight);
        }
        let warmth = (reference_root.r - reference_root.b) / max(reference_root.r, 0.025);
        let wide_weight = max(supported.x, supported.y) * confidence * (1.0 - smoothstep(0.08, 0.24, warmth));
        if wide_weight > wide_edge.a {
            wide_edge = vec4f(mix(local, vec3f(luma), 0.55), wide_weight);
        }
    }
    let solid_color = min(region_support.x, region_support.y) * smoothstep(0.18, 0.36, root_saturation(root));
    let broad_weight = wide_edge.a * (1.0 - solid_color);
    let result = select(narrow, vec4f(wide_edge.rgb, broad_weight), broad_weight > narrow.a);
    if result.a == 0.0 {
        return original;
    }
    return SRGB_TO_WORKING * mix(rgb, result.rgb, result.a);
}

fn adjust_detail(working: vec3f, uv: vec2f, raw: bool) -> vec3f {
    let sharpening = settings.detail.x;
    let noise = settings.detail.y;
    let color_noise = settings.detail_options.x;
    if sharpening == 0.0 && noise == 0.0 && color_noise == 0.0 {
        return working;
    }
    let center_luma = max(dot(working, LUMA_COEFF), 0.0);
    let center = sqrt(center_luma);
    if center < 0.0001 {
        return working;
    }
    let to_sensor = exp2(-0.5 * clamp(settings.tone.x + settings.balance.w, -10.0, 10.0));
    let sigma = luma_nr_sigma(noise) * to_sensor;
    let color_amount = sqrt(color_noise);
    let color_luma_sigma = mix(0.020, 0.060, color_amount);
    let color_sigma = mix(0.035, 0.115, color_amount);
    let color_scale = max(center, 0.025);
    let center_chroma = (working - vec3f(center_luma)) / color_scale;
    var average = center * 4.0;
    var spatial_total = 4.0;
    var weighted = average;
    var weight_total = spatial_total;
    var lo = center;
    var hi = center;
    var chroma_sum = center_chroma * 4.0;
    var chroma_weight = 4.0;
    for (var y = -1; y <= 1; y += 1) {
        for (var x = -1; x <= 1; x += 1) {
            if x == 0 && y == 0 {
                continue;
            }
            let offset = vec2f(f32(x), f32(y)) / settings.image;
            let neighbor_uv = clamp(uv + offset, vec2f(0.5) / settings.image, 1.0 - vec2f(0.5) / settings.image);
            let neighbor = sample_source(neighbor_uv);
            if neighbor.a <= 0.0 {
                continue;
            }
            let sample = working_color(neighbor.rgb, raw);
            let sample_luma = max(dot(sample, LUMA_COEFF), 0.0);
            let level = sqrt(sample_luma);
            let spatial = select(1.0, 2.0, x == 0 || y == 0) * neighbor.a;
            average += level * spatial;
            spatial_total += spatial;
            lo = min(lo, level);
            hi = max(hi, level);
            if noise > 0.0 {
                let difference = (level - center) / sigma;
                let weight = spatial * exp(-0.5 * difference * difference);
                weighted += level * weight;
                weight_total += weight;
            }
            if color_noise > 0.0 {
                // Smooth chroma in normalized units and preserve the center pixel's luminance.
                let chroma = (sample - vec3f(sample_luma)) / max(level, 0.025);
                let dy = (level - center) / color_luma_sigma;
                let dc = (chroma - center_chroma) / color_sigma;
                let w = spatial * exp(-0.5 * (dy * dy + dot(dc, dc)));
                chroma_sum += chroma * w;
                chroma_weight += w;
            }
        }
    }
    var level = mix(center, weighted / weight_total, sqrt(noise));
    if sharpening > 0.0 {
        // The default recreates the previous fixed threshold.
        let chosen = max(0.0001, 0.008 * (settings.detail_options.y / 15.0));
        let threshold = max(chosen, select(0.0, 0.5 * sigma, noise > 0.0));
        let band = sharpen_core(center - average / spatial_total, threshold);
        level = sharpen_luma(level, lo, hi, band, sharpening, select(0.03, 0.10, raw), 0.0);
    }
    let gain = level / center;
    var adjusted = working;
    if color_noise > 0.0 {
        adjusted += (chroma_sum / chroma_weight - center_chroma) * (color_amount * color_scale);
    }
    return adjusted * (gain * gain);
}

fn unrotated_uv(uv: vec2f) -> vec2f {
    switch u32(settings.detail.z) {
        case 1u: { return vec2f(uv.y, 1.0 - uv.x); }
        case 2u: { return vec2f(1.0) - uv; }
        case 3u: { return vec2f(1.0 - uv.y, uv.x); }
        default: { return uv; }
    }
}

fn finish_sdr(color: vec3f, luma_weights: vec3f, srgb: bool) -> vec3f {
    let luma = dot(color, luma_weights);
    let toe = 1.0 - smoothstep(0.0, 0.16, luma);
    let monochrome = settings.monochrome_weights.w > 0.0;
    let saturation = select(settings.finish.y, 0.0, monochrome);
    let vibrance = select(settings.tone_extra.z, 0.0, monochrome);
    let base = (color + (color - vec3f(luma)) * saturation) * exp2(1.5 * settings.finish.x * toe);
    let vibrant = apply_vibrance(base, vibrance, luma_weights, srgb);
    return filmic_brightness(vibrant, settings.tone_extra.y, luma_weights);
}

fn apply_curves(linear: vec3f) -> vec3f {
    let color = clamp(linear, vec3f(0.0), vec3f(1.0));
    if settings.detail.w == 0.0 {
        return color;
    }
    let last = CURVE_SAMPLES - 1u;
    let position = linear_to_srgb(color) * f32(last);
    var encoded = vec3f(0.0);
    for (var channel = 0u; channel < 3u; channel += 1u) {
        let lo = min(u32(position[channel]), last);
        let hi = min(lo + 1u, last);
        encoded[channel] = mix(settings.curve_table[lo][channel], settings.curve_table[hi][channel],
                               position[channel] - f32(lo));
    }
    return srgb_to_linear(encoded);
}

fn get_luma(color: vec3f) -> f32 {
    return dot(color, LUMA_COEFF);
}

fn camera_curve_value(knot: u32) -> f32 {
    return settings.camera_match.curve[knot / 4u][knot % 4u];
}

fn matched_display_linear(scene: vec3f, headroom: f32) -> vec3f {
    return srgb_to_linear(camera_transform(scene, settings.camera_match, settings.flags.w == 1.0, headroom));
}

fn raw_display_linear(color: vec3f) -> vec3f {
    if settings.camera_match.enabled == 1u {
        return matched_display_linear(color, 1.0);
    }
    if settings.flags.w > 0.0 {
        return agx_working_linear(color, 1.0);
    }
    return srgb_to_linear(basic_raw_curve(color));
}

fn canon_display_linear(color: vec3f) -> vec3f {
    return canon_render(canon_profile_input(color), settings.flags.w == 3.0);
}

fn canon_profile_input(color: vec3f) -> vec3f {
    return fit_gamut(WORKING_TO_SRGB * color, OUTPUT_GAMUT.w, OUTPUT_GAMUT.xyz);
}

fn display_lightness(scene_lightness: f32) -> f32 {
    let lightness = max(scene_lightness, 0.0);
    var gray = vec3f(lightness * lightness * lightness);
    if settings.flags.x == 3.0 {
        gray = raw_display_linear(gray);
        if settings.flags.w >= 2.0 {
            return signed_cbrt(dot(clamp(canon_display_linear(gray), vec3f(0.0), vec3f(1.0)), SRGB_LUMA_COEFF));
        }
    }
    return signed_cbrt(get_luma(clamp(gray, vec3f(0.0), vec3f(1.0))));
}

fn apply_monochrome_finish(curved: vec3f) -> vec3f {
    if settings.monochrome_weights.w == 0.0 {
        return curved;
    }
    let gray = srgb_to_linear(vec3f(dot(linear_to_srgb(curved), SRGB_LUMA_COEFF))).x;
    let shadow = settings.monochrome_tint.xy;
    let highlight = settings.monochrome_tint.zw;
    if all(shadow == vec2f(0.0)) && all(highlight == vec2f(0.0)) {
        return vec3f(gray);
    }
    let toned = monochrome_tone(gray, shadow, highlight, settings.monochrome_controls.x);
    return clamp(fit_gamut(WORKING_TO_SRGB * toned, 0.0, vec3f(0.0)), vec3f(0.0), vec3f(1.0));
}

fn sample_creative_lut(encoded: vec3f) -> vec3f {
    let coordinate = (encoded - settings.lut_min_strength.xyz) * settings.lut_scale_mode.xyz;
    return sample_lut_tetrahedral(creative_lut, coordinate);
}

fn blend_lut(linear: vec3f, lut_input: vec3f) -> vec3f {
    let encoded = linear_to_srgb(clamp(linear, vec3f(0.0), vec3f(1.0)));
    let graded = sample_creative_lut(lut_input);
    return srgb_to_linear(clamp(mix(encoded, graded, settings.lut_min_strength.w), vec3f(0.0), vec3f(1.0)));
}

fn finish_color(linear_srgb: vec3f) -> vec3f {
    let color = apply_monochrome_finish(apply_curves(linear_srgb));
    if settings.lut_min_strength.w > 0.0 && settings.lut_scale_mode.w == 0.0 {
        return blend_lut(color, linear_to_srgb(color));
    }
    return color;
}

fn photo_source_uv(uv: vec2f) -> vec2f {
    let crop_uv = mix(settings.crop.xy, settings.crop.zw, unrotated_uv(uv));
    let offset = (crop_uv - 0.5) * settings.image;
    let angle = radians(settings.view.w);
    let rotated = vec2f(cos(angle) * offset.x + sin(angle) * offset.y,
                         -sin(angle) * offset.x + cos(angle) * offset.y);
    var centered = rotated / settings.image;
    if settings.perspective_inverse[2].w > 0.0 {
        let coord = vec3f(centered, 1.0);
        let depth = dot(settings.perspective_inverse[2].xyz, coord);
        if abs(depth) < 1e-6 { return vec2f(-1.0); }
        centered = vec2f(dot(settings.perspective_inverse[0].xyz, coord),
                         dot(settings.perspective_inverse[1].xyz, coord)) / depth;
    }
    return centered + 0.5;
}

fn mask_source_uv(uv: vec2f) -> vec2f {
    if (u32(settings.lens_scales.x) & 1u) == 0u {
        return uv;
    }
    var offset = (uv * settings.image - 0.5 - settings.image * 0.5) / settings.lens_red.w;
    offset *= lens_distortion_factor(length(offset) * settings.lens_scales.y, settings.lens_distortion, vec2f(0.0));
    return (settings.image * 0.5 + offset + 0.5) / settings.image;
}

fn range_srgb(uv: vec2f) -> vec4f {
    let source = textureSampleLevel(original_photo, photo_sampler, uv, 0.0);
    var display = source.rgb;
    if settings.flags.x == 3.0 {
        let basic = srgb_to_linear(basic_raw_curve(source.rgb * exp2(settings.balance.w)));
        display = fit_gamut(WORKING_TO_SRGB * basic, OUTPUT_GAMUT.w, OUTPUT_GAMUT.xyz);
    }
    let encoded = linear_to_srgb(clamp(display, vec3f(0.0), vec3f(1.0)));
    return vec4f(round(encoded * 255.0) / 255.0, source.a);
}

fn range_coverage(source_uv: vec2f, color: vec4f, luminance: vec4f) -> f32 {
    let pixel = range_srgb(source_uv);
    if pixel.a <= 0.0 { return 0.0; }
    // The original parametric masks use sRGB distance and BT.601 luma with linear falloff.
    var coverage = 1.0;
    if color.w > 0.0 {
        let reference = range_srgb(color.xy);
        if reference.a <= 0.0 { return 0.0; }
        coverage = max(0.0, 1.0 - distance(pixel.rgb, reference.rgb) / (sqrt(3.0) * max(1.0 / 255.0, color.z)));
    }
    if luminance.w > 0.0 {
        let reference = range_srgb(luminance.xy);
        if reference.a <= 0.0 { return 0.0; }
        let lightness = abs(dot(pixel.rgb - reference.rgb, vec3f(0.299, 0.587, 0.114)));
        coverage = min(coverage, max(0.0, 1.0 - lightness / max(1.0 / 255.0, luminance.z)));
    }
    return coverage;
}

fn mask_influence(source_uv: vec2f, index: u32) -> f32 {
    if any(source_uv < vec2f(0.0)) || any(source_uv > vec2f(1.0)) {
        return 0.0;
    }
    let options = settings.local_layers[index * 2u + 1u];
    var mask = 1.0;
    if options.w > 0.0 {
        let size = vec2f(textureDimensions(local_masks));
        let uv = (source_uv * (size - 1.0) + 0.5) / size;
        mask = textureSampleLevel(local_masks, photo_sampler, uv, i32(index), 0.0).r;
    }
    let color = settings.local_ranges[index * 2u];
    let luminance = settings.local_ranges[index * 2u + 1u];
    if color.w > 0.0 || luminance.w > 0.0 {
        mask = min(mask, range_coverage(source_uv, color, luminance));
    }
    return select(mask, 1.0 - mask, options.z > 0.0);
}

fn local_adjustments(input: vec3f, uv: vec2f) -> vec3f {
    if settings.local_options.x == 0.0 {
        return input;
    }
    let source = mask_source_uv(uv);
    var color = input;
    for (var index = 0u; index < u32(settings.local_options.x); index += 1u) {
        let tone = settings.local_layers[index * 2u];
        let options = settings.local_layers[index * 2u + 1u];
        if options.y == 0.0 || (all(tone == vec4f(0.0)) && options.x == 0.0) { continue; }
        let influence = mask_influence(source, index) * options.y;
        if influence <= 0.0 { continue; }
        let level = log2(max(dot(color, LUMA_COEFF), 0.00001) / 0.18);
        let contrast = 0.6 * tone.y * clamp(level, -6.0, 4.0);
        let highlights = 1.5 * tone.z * smoothstep(0.0, 4.0, level);
        let shadows = 1.5 * tone.w * smoothstep(0.0, 5.0, -level);
        color *= exp2((tone.x + contrast + highlights + shadows) * influence);
        let gray = vec3f(dot(color, LUMA_COEFF));
        color = gray + (color - gray) * (1.0 + options.x * influence);
    }
    return color;
}

fn edited_pixel(uv: vec2f) -> vec4f {
    return edited_pixel_at_stage(uv, false, 1.0);
}

fn edited_pixel_at_stage(uv: vec2f, profile_input: bool, headroom: f32) -> vec4f {
    if settings.flags.x == 1.0 {
        return vec4f(test_pattern(uv) * exp2(settings.tone.x), 1.0);
    }
    let source_uv = photo_source_uv(uv);
    if any(source_uv < vec2f(0.0)) || any(source_uv > vec2f(1.0)) {
        return vec4f(0.0);
    }
    let source = sample_source(source_uv);
    if settings.flags.x == 5.0 {
        return source;
    }
    let raw = settings.flags.x == 3.0;
    let working = defringe(source, source_uv, raw);
    let present = apply_local_contrast(adjust_detail(working, source_uv, raw), source_uv, raw);
    var adjusted = local_adjustments(adjust_linear(apply_haze(present, source_uv, raw)), source_uv);
    if settings.monochrome_weights.w > 0.0 {
        let low = settings.monochrome_mix[0];
        let high = settings.monochrome_mix[1];
        let offsets = array(low.x, low.y, low.z, low.w, high.x, high.y, high.z, high.w);
        adjusted = monochrome_mix(adjusted, settings.monochrome_weights.xyz, offsets);
    } else if settings.finish.w > 0.0 {
        adjusted = mix_working_color(adjusted, settings.mixer);
    }
    if settings.camera_match.enabled == 1u && camera_is_grey(settings.camera_match.matrix) {
        adjusted = settings.camera_match.matrix * adjusted;
    }
    if settings.monochrome_weights.w == 0.0 {
        adjusted = apply_color_grading(
            adjusted, settings.grading[0], settings.grading[1], settings.grading[2], settings.grading[3],
            settings.grading_controls.x, settings.grading_controls.y,
        );
    }
    var display_linear = adjusted;
    if raw {
        display_linear = raw_display_linear(adjusted);
    }
    if headroom > 1.0 {
        // Preserve linear Rec. 2020 up to the PQ encoder. Display-referred tools
        // use their sRGB look on the base rendition and retain the highlight gain.
        var extended = adjusted;
        if raw {
            if settings.camera_match.enabled == 1u {
                extended = matched_display_linear(adjusted, headroom);
            } else if settings.flags.w == 1.0 {
                extended = agx_working_linear(adjusted, headroom);
            } else {
                let base = srgb_to_linear(basic_raw_curve(max(adjusted, vec3f(0.0))));
                let highlight = max(adjusted, vec3f(0.0)) * (BASIC_HDR_KNEE_LINEAR / BASIC_HDR_KNEE_SCENE);
                extended = select(hdr_soft_clip(highlight, headroom), base, adjusted <= vec3f(BASIC_HDR_KNEE_SCENE));
            }
        }
        extended = finish_sdr(extended, LUMA_COEFF, false);
        let canon = raw && settings.flags.w >= 2.0;
        if canon || settings.detail.w != 0.0 || settings.lut_min_strength.w > 0.0 || settings.monochrome_weights.w > 0.0 {
            var base = fit_gamut(WORKING_TO_SRGB * finish_sdr(display_linear, LUMA_COEFF, false), OUTPUT_GAMUT.w, OUTPUT_GAMUT.xyz);
            if canon {
                base = finish_sdr(canon_display_linear(display_linear), SRGB_LUMA_COEFF, true);
            }
            if settings.lut_min_strength.w > 0.0 && settings.lut_scale_mode.w != 0.0 {
                base = blend_lut(base, linear_to_vlog(WORKING_TO_SRGB * adjusted));
            }
            let gain = max(1.0, dot(extended, LUMA_COEFF));
            extended = SRGB_TO_WORKING * finish_color(base) * gain;
        }
        return vec4f(clamp(fit_gamut(extended, 0.0, vec3f(0.0)), vec3f(0.0), vec3f(headroom)), source.a);
    }
    if profile_input {
        return vec4f(canon_profile_input(display_linear), source.a);
    }
    let canon = raw && settings.flags.w >= 2.0;
    let compression = select(vec3f(0.0), OUTPUT_GAMUT.xyz, raw);
    let knee = select(0.0, OUTPUT_GAMUT.w, raw);
    if settings.lut_min_strength.w > 0.0 && settings.lut_scale_mode.w != 0.0 {
        var base = fit_gamut(WORKING_TO_SRGB * display_linear, knee, compression);
        if canon {
            base = canon_display_linear(display_linear);
        }
        let vlog = linear_to_vlog(WORKING_TO_SRGB * adjusted);
        let scene_grade = blend_lut(base, vlog);
        return vec4f(finish_color(finish_sdr(scene_grade, SRGB_LUMA_COEFF, true)), source.a);
    }
    if canon {
        let profile = canon_display_linear(display_linear);
        return vec4f(finish_color(finish_sdr(profile, SRGB_LUMA_COEFF, true)), source.a);
    }
    let adjusted_display = finish_sdr(display_linear, LUMA_COEFF, false);
    return vec4f(finish_color(fit_gamut(WORKING_TO_SRGB * adjusted_display, knee, compression)), source.a);
}

fn clipping(pixel: vec3f) -> vec2<bool> {
    let peak = max(pixel.r, max(pixel.g, pixel.b));
    return vec2(peak <= 0.002, peak >= 0.998);
}

fn display_color(color: vec3f) -> vec3f {
    if settings.flags.z == 0.0 { return color; }
    let encoded = linear_to_srgb(clamp(color, vec3f(0.0), vec3f(1.0)));
    let dims = vec3f(textureDimensions(monitor_lut));
    let coords = (encoded * (dims - 1.0) + 0.5) / dims;
    let monitor_encoded = textureSampleLevel(monitor_lut, photo_sampler, coords, 0.0).rgb;
    // The swapchain applies an sRGB transfer. Cancel it for already encoded monitor RGB.
    return srgb_to_linear(monitor_encoded);
}

const GOLDEN_RATIO: f32 = 1.61803398875;

fn grid_stroke(distance: f32) -> f32 {
    return 1.0 - smoothstep(0.2, 1.4, distance);
}

fn golden_spiral_distance(uv: vec2f, extent: vec2f, orientation: u32) -> f32 {
    let flip = vec2((orientation & 1u) != 0u, (orientation & 2u) != 0u);
    let mirrored = select(uv, 1.0 - uv, flip);
    let portrait = extent.y > extent.x;
    let golden_extent = vec2f(GOLDEN_RATIO, 1.0);
    var point = select(mirrored, mirrored.yx, portrait) * golden_extent;
    var pixels_per_unit = select(extent, extent.yx, portrait) / golden_extent;
    // Each square contains one quarter-circle. Rotate the remaining rectangle
    // and scale it back to the same golden rectangle for the next arc.
    for (var arc = 0u; arc < 12u; arc += 1u) {
        if point.x <= 1.0 {
            let delta = point - 1.0;
            let radius = length(delta);
            let gradient = length(delta / max(radius, 1e-5) / pixels_per_unit);
            return abs(radius - 1.0) / max(gradient, 1e-5);
        }
        point = vec2f(point.y, GOLDEN_RATIO - point.x) * GOLDEN_RATIO;
        pixels_per_unit = pixels_per_unit.yx / GOLDEN_RATIO;
    }
    return 2.0;
}

fn grid_division_distance(uv: vec2f, extent: vec2f, divisions: f32) -> f32 {
    let nearest = clamp(floor(uv * divisions + 0.5), vec2f(1.0), vec2f(divisions - 1.0));
    let distance = abs(uv - nearest / divisions) * extent;
    return min(distance.x, distance.y);
}

fn composition_grid(uv: vec2f, extent: vec2f) -> f32 {
    let grid = u32(settings.flags.y);
    if grid >= 4u {
        return grid_stroke(golden_spiral_distance(uv, extent, grid - 4u));
    }
    if grid == 3u {
        let split = 1.0 / GOLDEN_RATIO;
        let distance = min(abs(uv - split), abs(uv - (1.0 - split))) * extent;
        return grid_stroke(min(distance.x, distance.y));
    }
    let thirds = grid_stroke(grid_division_distance(uv, extent, 3.0));
    if grid == 2u {
        let distance = grid_division_distance(uv, extent, 9.0);
        let subdivisions = 0.4 * (1.0 - smoothstep(0.1, 1.0, distance));
        return max(thirds, subdivisions);
    }
    return thirds;
}

fn crop_overlay(uv: vec2f, extent: vec2f, input: vec3f) -> vec3f {
    let start = settings.draft_crop.xy;
    let end = settings.draft_crop.zw;
    let inside = all(uv >= start) && all(uv <= end);
    var color = input * select(0.36, 1.0, inside);
    let size = end - start;
    if inside && settings.flags.y > 0.0 {
        let grid = composition_grid((uv - start) / size, size * extent);
        color = mix(color, vec3f(0.9), 0.73 * grid);
    }
    let near = min(abs(uv - start), abs(uv - end)) * extent;
    let middle = abs(uv - (start + end) * 0.5) * extent;
    let horizontal = near.y <= 1.0 && uv.x >= start.x && uv.x <= end.x;
    let vertical = near.x <= 1.0 && uv.y >= start.y && uv.y <= end.y;
    let handle = (near.x <= 4.0 && (near.y <= 4.0 || middle.y <= 4.0)) ||
                 (near.y <= 4.0 && middle.x <= 4.0);
    if horizontal || vertical || handle {
        color = vec3f(0.95);
    }
    return color;
}

@fragment
fn fragment_main(input: VertexOutput) -> @location(0) vec4f {
    let color = viewport_pixel(input);
    let dim = settings.tone_extra.w;
    if dim == 0.0 { return color; }
    // Match the black scrim over the Compose UI in display-encoded RGB.
    return vec4f(srgb_to_linear(linear_to_srgb(color.rgb) * (1.0 - dim)), color.a);
}

fn viewport_pixel(input: VertexOutput) -> vec4f {
    // Match the X11 window's RapidRAW dark-theme backdrop on the sRGB swapchain.
    let matte = srgb_to_linear(vec3f(35.0 / 255.0));
    let position = input.position.xy - settings.compare.yw;
    if settings.detail_options.z != 0.0 && any(min(position, settings.viewport - position) < vec2f(1.0)) {
        return vec4f(srgb_to_linear(vec3f(0.68)), 1.0);
    }
    if settings.flags.x == 0.0 || any(position >= settings.viewport) {
        return vec4f(matte, 1.0);
    }

    var extent = settings.viewport;
    if settings.flags.x >= 2.0 {
        let available = settings.viewport;
        let cropped = settings.image * (settings.crop.zw - settings.crop.xy);
        let size = select(cropped, cropped.yx, u32(settings.detail.z) % 2u == 1u);
        let fit = min(available.x / size.x, available.y / size.y);
        extent = size * select(fit, settings.view.x, settings.view.x > 0.0);
    }
    let origin = (settings.viewport - extent) * 0.5 + settings.view.yz * extent;
    let uv = (position - origin) / extent;
    if any(uv < vec2f(0.0)) || any(uv > vec2f(1.0)) {
        return vec4f(matte, 1.0);
    }

    let pixel = edited_pixel(uv);
    var color = mix(matte, pixel.rgb, pixel.a);
    if settings.finish.z > 0.0 && pixel.a > 0.0 {
        let ends = clipping(linear_to_srgb(pixel.rgb * pixel.a));
        if ends.x {
            color = vec3f(0.02, 0.32, 1.0);
        } else if ends.y {
            color = vec3f(1.0, 0.035, 0.025);
        }
    }
    if settings.local_options.y > 0.0 && pixel.a > 0.0 {
        let coverage = mask_influence(mask_source_uv(photo_source_uv(uv)), u32(settings.local_options.y) - 1u);
        color = mix(color, vec3f(0.95, 0.028, 0.025), coverage * 0.48);
    }
    if settings.draft_crop.z > settings.draft_crop.x && settings.draft_crop.w > settings.draft_crop.y {
        color = crop_overlay(uv, extent, color);
        let line = (settings.horizon.zw - settings.horizon.xy) * extent;
        let len_sq = dot(line, line);
        if len_sq > 1.0 {
            let local = (uv - settings.horizon.xy) * extent;
            let along = clamp(dot(local, line) / len_sq, 0.0, 1.0);
            let distance = length(local - along * line);
            if distance < 2.6 { color = vec3f(0.02); }
            if distance < 1.2 { color = vec3f(0.95); }
        }
    } else if settings.flags.y > 0.0 {
        color = mix(color, vec3f(0.9), composition_grid(uv, extent));
    }
    for (var i = 0u; i < 4u; i += 1u) {
        let kind = settings.perspective_kinds[i];
        if kind == 0.0 { continue; }
        let guide = settings.perspective_guides[i];
        let line = (guide.zw - guide.xy) * extent;
        let len_sq = dot(line, line);
        if len_sq <= 1.0 { continue; }
        let local = (uv - guide.xy) * extent;
        let along = clamp(dot(local, line) / len_sq, 0.0, 1.0);
        let distance = length(local - along * line);
        let endpoint = min(length(local), length(local - line));
        if distance < 2.6 || endpoint < 4.0 { color = vec3f(0.02); }
        if distance < 1.25 || endpoint < 2.6 {
            color = select(vec3f(0.9, 0.58, 0.08), vec3f(0.12, 0.72, 0.9), kind == 1.0);
        }
    }
    let displayed = display_color(color);
    if settings.local_options.z == 2.0 {
        let top_left = min(settings.horizon.xy, settings.horizon.zw) * extent;
        let bottom_right = max(settings.horizon.xy, settings.horizon.zw) * extent;
        let p = uv * extent;
        let in_box = all(p >= top_left - 2.0) && all(p <= bottom_right + 2.0);
        let edges = min(abs(p - top_left), abs(p - bottom_right));
        if in_box && min(edges.x, edges.y) < 1.5 {
            return vec4f(0.97, 0.70, 0.22, 1.0);
        }
    } else if settings.local_options.z == 1.0 {
        let line = (settings.horizon.zw - settings.horizon.xy) * extent;
        let local = (uv - settings.horizon.xy) * extent;
        let along = dot(local, line) / max(dot(line, line), 1.0);
        if along >= 0.0 && along <= 1.0 && length(local - along * line) < 1.5 {
            return vec4f(0.97, 0.70, 0.22, 1.0);
        }
    }
    if settings.detail_options.w > 0.0 {
        let edge = abs(length((uv - settings.horizon.xy) * extent) - settings.horizon.z);
        if edge < 0.8 { return vec4f(0.92, 0.92, 0.92, 1.0); }
        if edge < 1.85 { return vec4f(0.025, 0.025, 0.025, 1.0); }
    }
    if settings.compare.x >= 0.0 {
        let horizontal = settings.compare.z > 0.0;
        let at = select(position, position.yx, horizontal);
        let mid = (max(origin, vec2f(0.0)) + min(origin + extent, settings.viewport)) * 0.5;
        let edge = abs(at.x - settings.compare.x);
        let grip = abs(at.y - select(mid.y, mid.x, horizontal));
        if edge <= 0.6 || (edge <= 7.0 && grip <= 1.0) {
            return vec4f(0.92, 0.92, 0.92, 1.0);
        }
        if edge <= 1.8 || (edge <= 8.0 && grip <= 2.5) {
            return vec4f(0.025, 0.025, 0.025, 1.0);
        }
    }
    return vec4f(displayed, 1.0);
}

@fragment
fn export_main(input: VertexOutput) -> @location(0) vec4f {
    let pixel = edited_pixel(input.uv);
    return vec4f(pixel.rgb * pixel.a, 1.0);
}

@fragment
fn profile_input_main(input: VertexOutput) -> @location(0) vec4f {
    let pixel = edited_pixel_at_stage(input.uv, true, 1.0);
    return vec4f(pixel.rgb * pixel.a, 1.0);
}

@fragment
fn hdr_export_main(input: VertexOutput) -> @location(0) vec4f {
    let pixel = edited_pixel_at_stage(input.uv, false, HDR_EXPORT_HEADROOM);
    return vec4f(pixel.rgb * pixel.a, 1.0);
}

@compute @workgroup_size(8, 8)
fn histogram_main(@builtin(global_invocation_id) id: vec3u) {
    let pixel = edited_pixel((vec2f(id.xy) + 0.5) / f32(HISTOGRAM_SIDE));
    if pixel.a <= 0.0 {
        return;
    }
    let encoded = linear_to_srgb(pixel.rgb * pixel.a);
    let bin = min(vec3u(encoded * f32(HISTOGRAM_BINS)), vec3u(HISTOGRAM_BINS - 1u));
    atomicAdd(&histogram[bin.r], 1u);
    atomicAdd(&histogram[HISTOGRAM_BINS + bin.g], 1u);
    atomicAdd(&histogram[2u * HISTOGRAM_BINS + bin.b], 1u);
    let ends = clipping(encoded);
    if ends.x {
        atomicAdd(&histogram[3u * HISTOGRAM_BINS], 1u);
    }
    if ends.y {
        atomicAdd(&histogram[3u * HISTOGRAM_BINS + 1u], 1u);
    }
    atomicAdd(&histogram[3u * HISTOGRAM_BINS + 2u], 1u);
}

@compute @workgroup_size(8, 8)
fn scope_main(@builtin(global_invocation_id) id: vec3u) {
    let size = vec2u(settings.viewport);
    if any(id.xy >= size) { return; }
    let uv = (vec2f(id.xy) + 0.5) / vec2f(size);
    let pixel = edited_pixel(uv);
    let valid = pixel.a > 0.0;
    let encoded = vec3u(round(linear_to_srgb(clamp(pixel.rgb * pixel.a, vec3f(0.0), vec3f(1.0))) * 255.0));
    let alpha = select(0u, 255u, valid);
    var coverage = 1.0;
    if settings.local_options.w > 0.0 && valid {
        let index = u32(settings.local_options.w) - 1u;
        let opacity = settings.local_layers[index * 2u + 1u].y;
        coverage = mask_influence(mask_source_uv(photo_source_uv(uv)), index) * opacity;
    }
    let rgba = encoded.r | (encoded.g << 8u) | (encoded.b << 16u) | (alpha << 24u);
    scope_pixels[id.y * size.x + id.x] = vec2u(rgba, u32(round(coverage * 65535.0)));
}
