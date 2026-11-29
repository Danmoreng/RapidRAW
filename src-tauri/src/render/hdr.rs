use crate::render::color_space::TransferCurve;

pub const MIDDLE_GREY: f32 = 0.18;
pub const REFERENCE_WHITE_NITS: f32 = 203.0;
pub(crate) const PQ_PEAK_NITS: f32 = 10000.0;
const PQ_M1: f32 = 2610.0 / 16384.0;
const PQ_M2: f32 = 2523.0 / 4096.0 * 128.0;
const PQ_C1: f32 = 3424.0 / 4096.0;
const PQ_C2: f32 = 2413.0 / 4096.0 * 32.0;
const PQ_C3: f32 = 2392.0 / 4096.0 * 32.0;

pub fn pq_to_relative(encoded: f32) -> f32 {
    let power = encoded.clamp(0.0, 1.0).powf(1.0 / PQ_M2);
    let linear = ((power - PQ_C1).max(0.0) / (PQ_C2 - PQ_C3 * power)).powf(1.0 / PQ_M1);
    linear * PQ_PEAK_NITS / REFERENCE_WHITE_NITS
}

pub fn pq_from_nits(nits: f32) -> f32 {
    let power = (nits / PQ_PEAK_NITS).clamp(0.0, 1.0).powf(PQ_M1);
    ((PQ_C1 + PQ_C2 * power) / (1.0 + PQ_C3 * power)).powf(PQ_M2)
}

const BASIC_BRIGHTNESS_GAMMA: f32 = 1.1;
const BASIC_CONTRAST_MIX: f32 = 0.75;
const SOFT_CLIP_START: f32 = 0.75;
pub const SDR_ROLLOFF_KNEE: f32 = 0.8;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Headroom(f32);

impl Default for Headroom {
    fn default() -> Self {
        Self::SDR
    }
}

impl Headroom {
    pub const SDR: Self = Self(1.0);
    pub const MIN_STOPS: f32 = 1.0;
    pub const MAX_STOPS: f32 = 4.0;
    pub const DEFAULT_STOPS: f32 = 2.0;

    pub fn from_stops(stops: f32) -> Self {
        Self(stops.clamp(Self::MIN_STOPS, Self::MAX_STOPS).exp2())
    }

    pub fn limited_to(self, ratio: f32) -> Self {
        Self(self.0.min(ratio).max(1.0))
    }

    pub fn ratio(self) -> f32 {
        self.0
    }

    pub fn is_hdr(self) -> bool {
        self.0 > 1.0
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Knee {
    pub scene: f32,
    pub display: f32,
}

pub fn scene_linear_knee(curve: impl Fn(f32) -> f32, from: f32, to: f32) -> Knee {
    const STEP: f32 = 1.01;
    let contrast =
        |scene: f32| (curve(scene * STEP) / curve(scene / STEP)).ln() / (STEP * STEP).ln();
    let (mut low, mut high) = (from, to);
    for _ in 0..40 {
        let middle = (low * high).sqrt();
        if contrast(middle) > 1.0 {
            low = middle;
        } else {
            high = middle;
        }
    }
    Knee {
        scene: low,
        display: curve(low),
    }
}

pub fn basic_raw_display(scene: f32) -> f32 {
    let srgb = TransferCurve::SRGB;
    let encoded = srgb
        .encode(scene.min(1.0))
        .powf(1.0 / BASIC_BRIGHTNESS_GAMMA);
    let contrast = encoded * encoded * (3.0 - 2.0 * encoded);
    srgb.decode(encoded + (contrast - encoded) * BASIC_CONTRAST_MIX)
}

pub fn shader_constants() -> String {
    let knee = scene_linear_knee(basic_raw_display, MIDDLE_GREY, 1.0);
    [
        ("BASIC_BRIGHTNESS_GAMMA", BASIC_BRIGHTNESS_GAMMA),
        ("BASIC_CONTRAST_MIX", BASIC_CONTRAST_MIX),
        ("BASIC_HDR_KNEE_SCENE", knee.scene),
        ("BASIC_HDR_KNEE_LINEAR", knee.display),
        ("HDR_SOFT_CLIP_START", SOFT_CLIP_START),
        ("SDR_ROLLOFF_KNEE", SDR_ROLLOFF_KNEE),
    ]
    .iter()
    .map(|(name, value)| format!("const {}: f32 = {:?};\n", name, value))
    .collect()
}
