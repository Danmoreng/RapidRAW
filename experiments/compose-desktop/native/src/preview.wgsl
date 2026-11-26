struct Parameters {
    viewport: vec2f,
    image: vec2f,
    exposure: f32,
    mode: f32,
    guides: f32,
    padding: f32,
}

@group(0) @binding(0) var<uniform> settings: Parameters;
@group(0) @binding(1) var photo: texture_2d<f32>;
@group(0) @binding(2) var photo_sampler: sampler;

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
        vec3f(0.32, 0.035, 0.025),
        vec3f(0.38, 0.22, 0.035),
        vec3f(0.045, 0.20, 0.08),
        vec3f(0.02, 0.19, 0.24),
        vec3f(0.04, 0.07, 0.32),
        vec3f(0.25, 0.07, 0.23),
    );
    let column = min(u32(uv.x * 6.0), 5u);
    if uv.y < 0.35 {
        return colors[column];
    }
    if uv.y > 0.72 {
        return vec3f(floor(uv.x * 12.0) / 12.0);
    }
    return vec3f(pow(uv.x, 2.0));
}

@fragment
fn fragment_main(input: VertexOutput) -> @location(0) vec4f {
    let matte = vec3f(0.009, 0.010, 0.012);
    if settings.mode == 0.0 {
        return vec4f(matte, 1.0);
    }
    var extent = settings.viewport;
    if settings.mode == 2.0 {
        let available = settings.viewport * 0.95;
        extent = settings.image * min(available.x / settings.image.x, available.y / settings.image.y);
    }
    let uv = (input.position.xy - (settings.viewport - extent) * 0.5) / extent;
    if any(uv < vec2f(0.0)) || any(uv > vec2f(1.0)) {
        return vec4f(matte, 1.0);
    }

    var source: vec4f;
    if settings.mode == 2.0 {
        source = textureSampleLevel(photo, photo_sampler, uv, 0.0);
    } else {
        source = vec4f(test_pattern(uv), 1.0);
    }
    var color = mix(matte, source.rgb * exp2(settings.exposure), source.a);
    if settings.guides > 0.0 {
        let grid_distance = min(abs(uv - vec2f(1.0 / 3.0)), abs(uv - vec2f(2.0 / 3.0))) * extent;
        let line_distance = min(grid_distance.x, grid_distance.y);
        color = mix(color, vec3f(0.9), 1.0 - smoothstep(0.2, 1.5, line_distance));
    }
    // Sampling decodes sRGB. The swapchain encodes the linear output.
    return vec4f(color, 1.0);
}
