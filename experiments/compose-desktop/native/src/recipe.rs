use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use crate::denoise::Bm3dSettings;

use crate::color_edits::{COLOR_RANGES, CURVE_POINTS, Curve, curves_default, mixer_default};
use crate::lens;
use crate::lut::ColorLut;
use crate::monochrome::Monochrome;
use crate::perspective::PerspectiveGuides;
use crate::raw::RawOptions;

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub(crate) enum RawProfile {
    #[serde(rename = "canon_r6m3_standard_v1")]
    Standard,
    #[serde(rename = "canon_r6m3_neutral_v1")]
    Neutral,
    #[serde(rename = "match_camera")]
    MatchCamera,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct GradeWheel {
    pub hue: f32,
    pub saturation: f32,
    pub luminance: f32,
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct ColorGrading {
    // Shadows, midtones, highlights, global.
    pub wheels: [GradeWheel; 4],
    pub blending: f32,
    pub balance: f32,
}

impl Default for ColorGrading {
    fn default() -> Self {
        Self {
            wheels: [GradeWheel::default(); 4],
            blending: Self::DEFAULT_BLENDING,
            balance: 0.0,
        }
    }
}

impl ColorGrading {
    const DEFAULT_BLENDING: f32 = 50.0;
    const WORDS: usize = 14;

    pub fn is_default(&self) -> bool {
        *self == Self::default()
    }

    fn wire(self) -> [f32; Self::WORDS] {
        let [shadows, midtones, highlights, global] = self.wheels;
        [
            shadows.hue, shadows.saturation, shadows.luminance,
            midtones.hue, midtones.saturation, midtones.luminance,
            highlights.hue, highlights.saturation, highlights.luminance,
            global.hue, global.saturation, global.luminance,
            self.blending, self.balance,
        ]
    }

    fn from_wire(wire: &[f32]) -> Self {
        let mut wheels = [GradeWheel::default(); 4];
        for (wheel, values) in wheels.iter_mut().zip(wire[..12].chunks_exact(3)) {
            *wheel = GradeWheel {
                hue: values[0].rem_euclid(360.0),
                saturation: values[1].clamp(0.0, 100.0),
                luminance: values[2].clamp(-100.0, 100.0),
            };
        }
        Self {
            wheels,
            blending: wire[12].clamp(0.0, 100.0),
            balance: wire[13].clamp(-100.0, 100.0),
        }
    }
}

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
    #[serde(skip_serializing_if = "is_zero")]
    pub crop_aspect: f32,
    #[serde(skip_serializing_if = "PerspectiveGuides::is_empty")]
    pub perspective: PerspectiveGuides,
    #[serde(skip_serializing_if = "is_zero")]
    pub whites: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub brightness: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub vibrance: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub clarity: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub structure: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub dehaze: f32,
    pub agx: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub raw_profile: Option<RawProfile>,
    pub blacks: f32,
    pub saturation: f32,
    pub sharpening: f32,
    pub luma_noise_reduction: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub color_noise_reduction: f32,
    #[serde(skip_serializing_if = "default_sharpening_threshold")]
    pub sharpening_threshold: f32,
    pub quarter_turns: u8,
    #[serde(skip_serializing_if = "lens_corrections_off")]
    pub lens_corrections: u8,
    #[serde(skip_serializing_if = "curves_default")]
    pub curves: [Curve; 4],
    #[serde(skip_serializing_if = "mixer_default")]
    pub color_mixer: [[f32; 3]; COLOR_RANGES],
    #[serde(skip_serializing_if = "ColorGrading::is_default")]
    pub color_grading: ColorGrading,
    #[serde(skip_serializing_if = "Monochrome::is_default")]
    pub monochrome: Monochrome,
    #[serde(skip_serializing_if = "ColorLut::is_default")]
    pub lut: ColorLut,
    #[serde(skip_serializing_if = "is_zero")]
    pub chromatic_aberration_red_cyan: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub chromatic_aberration_blue_yellow: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub defringe_purple: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub defringe_green: f32,
    #[serde(skip_serializing_if = "Bm3dSettings::is_off")]
    pub bm3d: Bm3dSettings,
    #[serde(skip_serializing_if = "is_zero")]
    pub lens_distortion_adjustment: f32,
    #[serde(skip_serializing_if = "is_zero")]
    pub lens_vignetting_adjustment: f32,
}

fn is_zero(value: &f32) -> bool {
    *value == 0.0
}

fn default_sharpening_threshold(value: &f32) -> bool {
    *value == Edit::DEFAULT_SHARPENING_THRESHOLD
}

fn lens_corrections_off(mask: &u8) -> bool {
    *mask == 0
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
            crop_aspect: 0.0,
            perspective: PerspectiveGuides::default(),
            whites: 0.0,
            brightness: 0.0,
            vibrance: 0.0,
            clarity: 0.0,
            structure: 0.0,
            dehaze: 0.0,
            agx: false,
            raw_profile: None,
            blacks: 0.0,
            saturation: 0.0,
            sharpening: 0.0,
            luma_noise_reduction: 0.0,
            color_noise_reduction: 0.0,
            sharpening_threshold: Self::DEFAULT_SHARPENING_THRESHOLD,
            quarter_turns: 0,
            lens_corrections: 0,
            curves: [Curve::default(); 4],
            color_mixer: [[0.0; 3]; COLOR_RANGES],
            color_grading: ColorGrading::default(),
            monochrome: Monochrome::default(),
            lut: ColorLut::default(),
            chromatic_aberration_red_cyan: 0.0,
            chromatic_aberration_blue_yellow: 0.0,
            defringe_purple: 0.0,
            defringe_green: 0.0,
            bm3d: Bm3dSettings::default(),
            lens_distortion_adjustment: 0.0,
            lens_vignetting_adjustment: 0.0,
        }
    }
}

impl Edit {
    // Older local recipes can carry the retired fourth lens flag.
    pub(crate) const LEGACY_LENS_FLAGS: u8 = lens::ALL | 0x08;

    pub(crate) fn raw_options(self) -> RawOptions {
        RawOptions {
            lens_ca: self.lens_corrections & lens::CHROMATIC_ABERRATION != 0,
            match_camera: self.matches_camera(),
        }
    }

    const BASE_LENGTH: usize = 18;
    const CURVE_LENGTH: usize = 1 + 2 * CURVE_POINTS;
    const MIXER_OFFSET: usize = Self::BASE_LENGTH + 4 * Self::CURVE_LENGTH;
    const CROP_ASPECT_INDEX: usize = Self::MIXER_OFFSET + COLOR_RANGES * 3;
    const GLOBAL_OFFSET: usize = Self::CROP_ASPECT_INDEX + 1;
    const DETAIL_OFFSET: usize = Self::GLOBAL_OFFSET + 6;
    const PERSPECTIVE_OFFSET: usize = Self::DETAIL_OFFSET + 2;
    const GRADING_OFFSET: usize = Self::PERSPECTIVE_OFFSET + PerspectiveGuides::WORDS;
    pub const MONOCHROME_OFFSET: usize = Self::GRADING_OFFSET + ColorGrading::WORDS;
    pub const LUT_OFFSET: usize = Self::MONOCHROME_OFFSET + Monochrome::WORDS;
    pub const CHROMATIC_ABERRATION_OFFSET: usize = Self::LUT_OFFSET + ColorLut::WORDS;
    pub const DEFRINGE_OFFSET: usize = Self::CHROMATIC_ABERRATION_OFFSET + 2;
    pub const BM3D_OFFSET: usize = Self::DEFRINGE_OFFSET + 2;
    pub const LENS_ADJUSTMENT_OFFSET: usize = Self::BM3D_OFFSET + 2;
    pub const LENGTH: usize = Self::LENS_ADJUSTMENT_OFFSET + 2;
    const DEFAULT_SHARPENING_THRESHOLD: f32 = 15.0;

    pub fn accepts_length(length: usize) -> bool {
        matches!(
            length,
            Self::DETAIL_OFFSET
                | Self::PERSPECTIVE_OFFSET
                | Self::GRADING_OFFSET
                | Self::MONOCHROME_OFFSET
                | Self::LUT_OFFSET
                | Self::CHROMATIC_ABERRATION_OFFSET
                | Self::DEFRINGE_OFFSET
                | Self::BM3D_OFFSET
                | Self::LENS_ADJUSTMENT_OFFSET
                | Self::LENGTH
        )
    }

    // Callers validate the pointer and the length before borrowing the FFI buffer.
    pub unsafe fn read_wire(pointer: *const f32, length: usize) -> Result<Self> {
        Self::from_wire(unsafe { std::slice::from_raw_parts(pointer, length) })
    }

    pub fn from_wire(wire: &[f32]) -> Result<Self> {
        ensure!(Self::accepts_length(wire.len()), "Unsupported edit parameters.");
        let mut values = [0.0; Self::LENGTH];
        values[Self::DETAIL_OFFSET + 1] = Self::DEFAULT_SHARPENING_THRESHOLD;
        values[Self::GRADING_OFFSET..Self::MONOCHROME_OFFSET].copy_from_slice(&ColorGrading::default().wire());
        values[Self::LUT_OFFSET..Self::CHROMATIC_ABERRATION_OFFSET]
            .copy_from_slice(&ColorLut::default().wire());
        values[..wire.len()].copy_from_slice(wire);
        Self::from_values(values)
    }

    pub unsafe fn write_wire(self, pointer: *mut f32, length: usize) {
        unsafe { std::ptr::copy_nonoverlapping(self.values().as_ptr(), pointer, length) };
    }

    pub fn has_detail_settings(self) -> bool {
        self.color_noise_reduction != 0.0 || !default_sharpening_threshold(&self.sharpening_threshold)
    }

    pub fn has_manual_ca(self) -> bool {
        self.chromatic_aberration_red_cyan != 0.0 || self.chromatic_aberration_blue_yellow != 0.0
    }

    pub fn has_defringe(self) -> bool {
        self.defringe_purple != 0.0 || self.defringe_green != 0.0
    }

    pub fn has_lens_adjustments(self) -> bool {
        self.lens_distortion_adjustment != 0.0 || self.lens_vignetting_adjustment != 0.0
    }

    pub fn output_size(self, source_width: u32, source_height: u32) -> (u32, u32) {
        let [left, top, right, bottom] = self.crop;
        let width = (source_width as f32 * (right - left)).round().max(1.0) as u32;
        let height = (source_height as f32 * (bottom - top)).round().max(1.0) as u32;
        if self.quarter_turns % 2 == 1 { (height, width) } else { (width, height) }
    }

    pub fn global_values(self) -> [f32; 6] {
        [self.whites, self.brightness, self.vibrance, self.clarity, self.structure, self.dehaze]
    }

    pub(crate) fn matches_camera(self) -> bool {
        self.raw_profile == Some(RawProfile::MatchCamera)
    }

    pub fn profile_code(self) -> f32 {
        match self.raw_profile {
            Some(RawProfile::Standard) => 2.0,
            Some(RawProfile::Neutral) => 3.0,
            Some(RawProfile::MatchCamera) => 4.0 + u8::from(self.agx) as f32,
            None => u8::from(self.agx) as f32,
        }
    }

    pub fn values(self) -> [f32; Self::LENGTH] {
        let [left, top, right, bottom] = self.crop;
        let mut values = [0.0; Self::LENGTH];
        values[..Self::BASE_LENGTH].copy_from_slice(&[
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
            self.profile_code(),
            self.blacks,
            self.saturation,
            self.sharpening,
            self.luma_noise_reduction,
            f32::from(self.quarter_turns),
            f32::from(self.lens_corrections),
        ]);
        for (slot, curve) in values[Self::BASE_LENGTH..Self::MIXER_OFFSET]
            .chunks_exact_mut(Self::CURVE_LENGTH)
            .zip(self.curves)
        {
            slot[0] = curve.points().len() as f32;
            for (target, point) in slot[1..].chunks_exact_mut(2).zip(curve.points()) {
                target.copy_from_slice(point);
            }
        }
        values[Self::MIXER_OFFSET..Self::CROP_ASPECT_INDEX].copy_from_slice(self.color_mixer.as_flattened());
        values[Self::CROP_ASPECT_INDEX] = self.crop_aspect;
        values[Self::GLOBAL_OFFSET..Self::DETAIL_OFFSET].copy_from_slice(&self.global_values());
        values[Self::DETAIL_OFFSET..Self::PERSPECTIVE_OFFSET]
            .copy_from_slice(&[self.color_noise_reduction, self.sharpening_threshold]);
        values[Self::PERSPECTIVE_OFFSET..Self::GRADING_OFFSET]
            .copy_from_slice(&self.perspective.wire());
        values[Self::GRADING_OFFSET..Self::MONOCHROME_OFFSET].copy_from_slice(&self.color_grading.wire());
        values[Self::MONOCHROME_OFFSET..Self::LUT_OFFSET].copy_from_slice(&self.monochrome.wire());
        values[Self::LUT_OFFSET..Self::CHROMATIC_ABERRATION_OFFSET].copy_from_slice(&self.lut.wire());
        values[Self::CHROMATIC_ABERRATION_OFFSET..Self::DEFRINGE_OFFSET].copy_from_slice(&[
            self.chromatic_aberration_red_cyan,
            self.chromatic_aberration_blue_yellow,
        ]);
        values[Self::DEFRINGE_OFFSET..Self::BM3D_OFFSET].copy_from_slice(&[self.defringe_purple, self.defringe_green]);
        values[Self::BM3D_OFFSET..Self::LENS_ADJUSTMENT_OFFSET]
            .copy_from_slice(&[self.bm3d.method.code(), self.bm3d.strength]);
        values[Self::LENS_ADJUSTMENT_OFFSET..]
            .copy_from_slice(&[self.lens_distortion_adjustment, self.lens_vignetting_adjustment]);
        values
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
            profile_code,
            blacks,
            saturation,
            sharpening,
            luma_noise_reduction,
            quarter_turns,
            lens_corrections,
        ] = *values.first_chunk::<{ Self::BASE_LENGTH }>().unwrap();
        ensure!(
            values.iter().all(|v| v.is_finite()),
            "Edit values must be finite."
        );
        let raw_profile = match profile_code {
            0.0 | 1.0 => None,
            2.0 => Some(RawProfile::Standard),
            3.0 => Some(RawProfile::Neutral),
            4.0 | 5.0 => Some(RawProfile::MatchCamera),
            _ => anyhow::bail!("Unknown RAW profile."),
        };
        ensure!(
            matches!(quarter_turns, 0.0 | 1.0 | 2.0 | 3.0),
            "Invalid orientation."
        );
        ensure!(
            (0.0..=f32::from(Self::LEGACY_LENS_FLAGS)).contains(&lens_corrections)
                && lens_corrections.fract() == 0.0,
            "Invalid lens correction selection."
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
        let mut curves = [Curve::default(); 4];
        for (curve, slot) in curves
            .iter_mut()
            .zip(values[Self::BASE_LENGTH..Self::MIXER_OFFSET].chunks_exact(Self::CURVE_LENGTH))
        {
            let count = slot[0];
            ensure!(
                count.fract() == 0.0 && (0.0..=CURVE_POINTS as f32).contains(&count),
                "Invalid RGB curve point count."
            );
            let points = slot[1..1 + count as usize * 2].as_chunks::<2>().0;
            *curve = Curve::new(points)?;
        }
        let crop_aspect = values[Self::CROP_ASPECT_INDEX];
        let [whites, brightness, vibrance, clarity, structure, dehaze] = values[Self::GLOBAL_OFFSET..Self::DETAIL_OFFSET]
            .first_chunk::<6>().unwrap().map(|value| value.clamp(-100.0, 100.0));
        ensure!(
            matches!(crop_aspect, -1.0 | 0.0) || (0.05..=20.0).contains(&crop_aspect),
            "Invalid crop aspect ratio."
        );
        let mut color_mixer = [[0.0; 3]; COLOR_RANGES];
        for (value, source) in color_mixer
            .as_flattened_mut()
            .iter_mut()
            .zip(&values[Self::MIXER_OFFSET..Self::CROP_ASPECT_INDEX])
        {
            *value = source.clamp(-100.0, 100.0);
        }
        Ok(Self {
            exposure: exposure.clamp(-5.0, 5.0),
            temperature: temperature.clamp(-100.0, 100.0),
            tint: tint.clamp(-100.0, 100.0),
            contrast: contrast.clamp(-100.0, 100.0),
            highlights: highlights.clamp(-100.0, 100.0),
            shadows: shadows.clamp(-100.0, 100.0),
            angle: angle.clamp(-30.0, 30.0),
            crop: [left, top, right, bottom],
            crop_aspect,
            perspective: PerspectiveGuides::from_wire(&values[Self::PERSPECTIVE_OFFSET..Self::GRADING_OFFSET])?,
            whites,
            brightness,
            vibrance,
            clarity,
            structure,
            dehaze,
            agx: matches!(profile_code, 1.0 | 5.0),
            raw_profile,
            blacks: blacks.clamp(-100.0, 100.0),
            saturation: saturation.clamp(-100.0, 100.0),
            sharpening: sharpening.clamp(0.0, 100.0),
            luma_noise_reduction: luma_noise_reduction.clamp(0.0, 100.0),
            color_noise_reduction: values[Self::DETAIL_OFFSET].clamp(0.0, 100.0),
            sharpening_threshold: values[Self::DETAIL_OFFSET + 1].clamp(0.0, 80.0),
            quarter_turns: quarter_turns as u8,
            lens_corrections: lens_corrections as u8 & lens::ALL,
            curves,
            color_mixer,
            color_grading: ColorGrading::from_wire(&values[Self::GRADING_OFFSET..Self::MONOCHROME_OFFSET]),
            monochrome: Monochrome::from_wire(&values[Self::MONOCHROME_OFFSET..Self::LUT_OFFSET])?,
            lut: ColorLut::from_wire(&values[Self::LUT_OFFSET..Self::CHROMATIC_ABERRATION_OFFSET])?,
            chromatic_aberration_red_cyan: values[Self::CHROMATIC_ABERRATION_OFFSET].clamp(-100.0, 100.0),
            chromatic_aberration_blue_yellow: values[Self::CHROMATIC_ABERRATION_OFFSET + 1].clamp(-100.0, 100.0),
            defringe_purple: values[Self::DEFRINGE_OFFSET].clamp(0.0, 100.0),
            defringe_green: values[Self::DEFRINGE_OFFSET + 1].clamp(0.0, 100.0),
            bm3d: Bm3dSettings::from_values(
                values[Self::BM3D_OFFSET], values[Self::BM3D_OFFSET + 1],
            )?,
            lens_distortion_adjustment: values[Self::LENS_ADJUSTMENT_OFFSET].clamp(-100.0, 100.0),
            lens_vignetting_adjustment: values[Self::LENS_ADJUSTMENT_OFFSET + 1].clamp(-100.0, 100.0),
        })
    }
}
