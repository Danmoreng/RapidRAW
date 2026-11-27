use glam::{Vec2, Vec3};
use serde::{Deserialize, Serialize};

use crate::render::color_grading::{hue_to_linear_srgb, oklab_hue_direction};
use crate::render::color_space::working_to_srgb;

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[repr(u8)]
#[serde(rename_all = "camelCase")]
pub(crate) enum FilmResponse {
    #[default]
    Neutral = 0,
    Panchromatic = 1,
    Balanced = 2,
    OrthoPanchromatic = 3,
    ExtendedRed = 4,
    Orthochromatic = 5,
    Infrared = 6,
}

pub(crate) fn monochrome_response(
    film: FilmResponse,
    filter_hue: f32,
    filter_strength: f32,
) -> (Vec3, [f32; 8]) {
    let (film, mix) = match film {
        FilmResponse::Neutral => (Vec3::new(0.2126, 0.7152, 0.0722), [0.0; 8]),
        FilmResponse::Panchromatic => (Vec3::new(0.19, 0.36, 0.45), [0.0; 8]),
        FilmResponse::Balanced => (Vec3::new(0.33, 0.36, 0.31), [0.0; 8]),
        FilmResponse::OrthoPanchromatic => (Vec3::new(0.237, 0.418, 0.345), [0.0; 8]),
        FilmResponse::ExtendedRed => (Vec3::new(0.45, 0.35, 0.20), [0.0; 8]),
        FilmResponse::Orthochromatic => (Vec3::new(0.0, 0.4, 0.6), [0.0; 8]),
        FilmResponse::Infrared => (
            Vec3::new(0.45, 0.55, 0.0),
            [0.3, 0.3, 0.6, 1.0, -0.5, -1.0, -0.3, 0.2],
        ),
    };
    let strength = (filter_strength / 100.0).clamp(0.0, 1.0);
    let filter = Vec3::ONE.lerp(hue_to_linear_srgb(filter_hue), strength);
    let filtered = (film * filter).max(Vec3::ZERO);
    let sum = filtered.x + filtered.y + filtered.z;
    let weights = working_to_srgb().transpose()
        * if sum > 1e-4 { filtered / sum } else { film };
    (weights, mix)
}

pub(crate) fn monochrome_tone_components(hue: f32, saturation: f32) -> Vec2 {
    oklab_hue_direction(hue) * (saturation.clamp(0.0, 100.0) / 800.0)
}
