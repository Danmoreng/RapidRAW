struct LensTcaParameters {
    size: vec2u,
    center: vec2f,
    red: vec4f,
    blue: vec4f,
}

@group(0) @binding(0) var<uniform> lens: LensTcaParameters;
@group(0) @binding(1) var<storage, read> camera_rgb: array<f32>;
@group(0) @binding(2) var<storage, read_write> corrected_rgb: array<f32>;

fn camera_component(p: vec2u, channel: u32) -> f32 {
    return camera_rgb[3u * (p.y * lens.size.x + p.x) + channel];
}

fn camera_sample(position: vec2f, channel: u32) -> f32 {
    let p = clamp(position, vec2f(0.0), vec2f(lens.size - 1u));
    let lo = vec2u(p);
    let hi = min(lo + 1u, lens.size - 1u);
    let fraction = p - vec2f(lo);
    let top = mix(camera_component(lo, channel), camera_component(vec2u(hi.x, lo.y), channel), fraction.x);
    let bottom = mix(camera_component(vec2u(lo.x, hi.y), channel), camera_component(hi, channel), fraction.x);
    return mix(top, bottom, fraction.y);
}

@compute @workgroup_size(16, 16)
fn correct_lens_tca(@builtin(global_invocation_id) id: vec3u) {
    if any(id.xy >= lens.size) { return; }
    let p = vec2f(id.xy);
    let d = p - lens.center;
    let radius = length(d) * lens.red.w;
    let offset = 3u * (id.y * lens.size.x + id.x);
    corrected_rgb[offset] = camera_sample(p + d * (lens_tca_factor(radius, lens.red.xyz) - 1.0), 0u);
    corrected_rgb[offset + 1u] = camera_rgb[offset + 1u];
    corrected_rgb[offset + 2u] = camera_sample(p + d * (lens_tca_factor(radius, lens.blue.xyz) - 1.0), 2u);
}
