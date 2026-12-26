fn lens_distortion_factor(r: f32, k: vec4f, h: vec2f) -> f32 {
    return 1.0 + r * (k.x + r * (k.y + r * (k.z + r * (k.w + r * (h.x + r * h.y)))));
}

fn lens_tca_factor(r: f32, k: vec3f) -> f32 {
    return k.x + r * (k.y + r * k.z);
}

fn lens_vignette_falloff(r2: f32, k: vec3f) -> f32 {
    return 1.0 + r2 * (k.x + r2 * (k.y + r2 * k.z));
}
