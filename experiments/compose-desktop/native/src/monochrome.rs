use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};

use crate::render::monochrome::{FilmResponse, monochrome_response, monochrome_tone_components};

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Monochrome {
    pub enabled: bool,
    film: FilmResponse,
    filter_hue: f32,
    filter_strength: f32,
    mix: [f32; 8],
    shadow_hue: f32,
    shadow_saturation: f32,
    highlight_hue: f32,
    highlight_saturation: f32,
    toning_balance: f32,
}

impl Monochrome {
    pub const WORDS: usize = 17;
    pub const GPU_WORDS: usize = 20;

    pub fn is_default(&self) -> bool {
        *self == Self::default()
    }

    pub fn wire(self) -> [f32; Self::WORDS] {
        let mut values = [0.0; Self::WORDS];
        values[..4].copy_from_slice(&[
            u8::from(self.enabled) as f32,
            self.film as u8 as f32,
            self.filter_hue,
            self.filter_strength,
        ]);
        values[4..12].copy_from_slice(&self.mix);
        values[12..].copy_from_slice(&[
            self.shadow_hue,
            self.shadow_saturation,
            self.highlight_hue,
            self.highlight_saturation,
            self.toning_balance,
        ]);
        values
    }

    pub fn from_wire(values: &[f32]) -> Result<Self> {
        ensure!(matches!(values[0], 0.0 | 1.0), "Invalid monochrome mode.");
        let film = match values[1] {
            0.0 => FilmResponse::Neutral,
            1.0 => FilmResponse::Panchromatic,
            2.0 => FilmResponse::Balanced,
            3.0 => FilmResponse::OrthoPanchromatic,
            4.0 => FilmResponse::ExtendedRed,
            5.0 => FilmResponse::Orthochromatic,
            6.0 => FilmResponse::Infrared,
            _ => anyhow::bail!("Unknown monochrome film response."),
        };
        Ok(Self {
            enabled: values[0] == 1.0,
            film,
            filter_hue: values[2].rem_euclid(360.0),
            filter_strength: values[3].clamp(0.0, 100.0),
            mix: values[4..12].first_chunk::<8>().unwrap().map(|value| value.clamp(-100.0, 100.0)),
            shadow_hue: values[12].rem_euclid(360.0),
            shadow_saturation: values[13].clamp(0.0, 100.0),
            highlight_hue: values[14].rem_euclid(360.0),
            highlight_saturation: values[15].clamp(0.0, 100.0),
            toning_balance: values[16].clamp(-100.0, 100.0),
        })
    }

    pub fn parameters(self) -> [f32; Self::GPU_WORDS] {
        let (weights, mut mix) = monochrome_response(self.film, self.filter_hue, self.filter_strength);
        for (response, offset) in mix.iter_mut().zip(self.mix) {
            *response = (*response + offset / 100.0).clamp(-1.0, 1.0);
        }
        let shadow = monochrome_tone_components(self.shadow_hue, self.shadow_saturation);
        let highlight = monochrome_tone_components(self.highlight_hue, self.highlight_saturation);
        let mut values = [0.0; Self::GPU_WORDS];
        values[..4].copy_from_slice(&[weights.x, weights.y, weights.z, 1.0]);
        values[4..12].copy_from_slice(&mix);
        values[12..16].copy_from_slice(&[shadow.x, shadow.y, highlight.x, highlight.y]);
        values[16] = self.toning_balance / 100.0;
        values
    }
}
