@group(0) @binding(0) var<uniform> exposure: f32;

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

@fragment
fn fragment_main(input: VertexOutput) -> @location(0) vec4f {
    let colors = array(
        vec3f(0.32, 0.035, 0.025),
        vec3f(0.38, 0.22, 0.035),
        vec3f(0.045, 0.20, 0.08),
        vec3f(0.02, 0.19, 0.24),
        vec3f(0.04, 0.07, 0.32),
        vec3f(0.25, 0.07, 0.23),
    );
    let column = min(u32(input.uv.x * 6.0), 5u);
    let ramp = vec3f(pow(input.uv.x, 2.0));
    let steps = vec3f(floor(input.uv.x * 12.0) / 12.0);
    var color = ramp;
    if input.uv.y < 0.35 {
        color = colors[column];
    } else if input.uv.y > 0.72 {
        color = steps;
    }
    // The fragment shader writes linear-light RGB. The sRGB attachment encodes it.
    return vec4f(color * exp2(exposure), 1.0);
}
