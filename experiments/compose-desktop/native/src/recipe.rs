use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Edit {
    pub exposure: f32,
    pub temperature: f32,
    pub tint: f32,
    pub contrast: f32,
    pub highlights: f32,
    pub shadows: f32,
    pub angle: f32,
    pub crop: [f32; 4],
    pub agx: bool,
    pub blacks: f32,
    pub saturation: f32,
    pub sharpening: f32,
    pub luma_noise_reduction: f32,
    pub quarter_turns: u8,
}

impl Default for Edit {
    fn default() -> Self {
        Self {
            exposure: 0.0,
            temperature: 0.0,
            tint: 0.0,
            contrast: 0.0,
            highlights: 0.0,
            shadows: 0.0,
            angle: 0.0,
            crop: [0.0, 0.0, 1.0, 1.0],
            agx: false,
            blacks: 0.0,
            saturation: 0.0,
            sharpening: 0.0,
            luma_noise_reduction: 0.0,
            quarter_turns: 0,
        }
    }
}

impl Edit {
    pub const LENGTH: usize = 17;

    pub fn values(self) -> [f32; Self::LENGTH] {
        let [left, top, right, bottom] = self.crop;
        [
            self.exposure,
            self.temperature,
            self.tint,
            self.contrast,
            self.highlights,
            self.shadows,
            self.angle,
            left,
            top,
            right,
            bottom,
            u8::from(self.agx) as f32,
            self.blacks,
            self.saturation,
            self.sharpening,
            self.luma_noise_reduction,
            f32::from(self.quarter_turns),
        ]
    }

    pub fn from_values(values: [f32; Self::LENGTH]) -> Result<Self> {
        let [
            exposure,
            temperature,
            tint,
            contrast,
            highlights,
            shadows,
            angle,
            left,
            top,
            right,
            bottom,
            tone_mapper,
            blacks,
            saturation,
            sharpening,
            luma_noise_reduction,
            quarter_turns,
        ] = values;
        ensure!(
            values.iter().all(|v| v.is_finite()),
            "Edit values must be finite."
        );
        ensure!(
            tone_mapper == 0.0 || tone_mapper == 1.0,
            "Unknown RAW tone mapper."
        );
        ensure!(
            matches!(quarter_turns, 0.0 | 1.0 | 2.0 | 3.0),
            "Invalid orientation."
        );
        ensure!(
            (0.0..=1.0).contains(&left)
                && (0.0..=1.0).contains(&top)
                && (0.0..=1.0).contains(&right)
                && (0.0..=1.0).contains(&bottom)
                && right - left >= 0.01
                && bottom - top >= 0.01,
            "The crop is out of bounds."
        );
        Ok(Self {
            exposure: exposure.clamp(-5.0, 5.0),
            temperature: temperature.clamp(-100.0, 100.0),
            tint: tint.clamp(-100.0, 100.0),
            contrast: contrast.clamp(-100.0, 100.0),
            highlights: highlights.clamp(-100.0, 100.0),
            shadows: shadows.clamp(-100.0, 100.0),
            angle: angle.clamp(-30.0, 30.0),
            crop: [left, top, right, bottom],
            agx: tone_mapper == 1.0,
            blacks: blacks.clamp(-100.0, 100.0),
            saturation: saturation.clamp(-100.0, 100.0),
            sharpening: sharpening.clamp(0.0, 100.0),
            luma_noise_reduction: luma_noise_reduction.clamp(0.0, 100.0),
            quarter_turns: quarter_turns as u8,
        })
    }
}
