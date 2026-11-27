// EOS R6 Mark III approximations measured from same-exposure camera JPEGs.
// The curves and chroma transforms are fitted in encoded sRGB after AgX.
const CANON_LUMA_INPUT = array(0.0, 0.025, 0.075, 0.16, 0.30, 0.48, 0.65, 0.82, 1.0);
const CANON_STANDARD_LUMA = array(0.0, 0.014065, 0.051211, 0.126589, 0.286262, 0.498240, 0.696271, 0.873071, 1.0);
const CANON_NEUTRAL_LUMA = array(0.0, 0.014312, 0.052740, 0.129181, 0.288742, 0.484506, 0.655188, 0.831761, 1.0);

fn canon_luma(luma: f32, curve: array<f32, 9>) -> f32 {
    for (var i = 1u; i < 9u; i += 1u) {
        let upper = CANON_LUMA_INPUT[i];
        if luma <= upper {
            let lower = CANON_LUMA_INPUT[i - 1u];
            return mix(curve[i - 1u], curve[i], (luma - lower) / (upper - lower));
        }
    }
    return 1.0;
}

fn canon_render(linear: vec3f, neutral: bool) -> vec3f {
    let encoded = linear_to_srgb(clamp(linear, vec3f(0.0), vec3f(1.0)));
    let luma = dot(encoded, SRGB_LUMA_COEFF);
    let chroma = encoded.rb - luma;
    var curve = CANON_STANDARD_LUMA;
    var chroma_matrix = vec4f(1.190144, 0.060808, -0.106012, 1.022873);
    if neutral {
        curve = CANON_NEUTRAL_LUMA;
        chroma_matrix = vec4f(1.096485, 0.061632, -0.096090, 0.952945);
    }
    let red = dot(chroma_matrix.xy, chroma);
    let blue = dot(chroma_matrix.zw, chroma);
    let green = -(SRGB_LUMA_COEFF.r * red + SRGB_LUMA_COEFF.b * blue) / SRGB_LUMA_COEFF.g;
    let color = vec3f(canon_luma(luma, curve)) + vec3f(red, green, blue);
    return srgb_to_linear(clamp(color, vec3f(0.0), vec3f(1.0)));
}
