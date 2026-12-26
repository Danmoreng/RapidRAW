use std::ffi::CString;
use std::sync::OnceLock;

use include_dir::{Dir, include_dir};
use rawler::analyze::FormatDump;
use rawler::decoders::{Decoder, RawMetadata};
use rawler::formats::tiff::reader::TiffReader;

use crate::lens_profile::{
    CalibrationElement, Lens, LensDatabase, LensProfile, Shot, crop_score, distortion_terms,
    strip_maker_prefix, tca_terms,
};
use crate::lens_warp::{auto_crop_scale, normalize_distortion, radial_polynomial};

pub(crate) const DISTORTION: u8 = 1;
pub(crate) const CHROMATIC_ABERRATION: u8 = 2;
pub(crate) const VIGNETTING: u8 = 4;
pub(crate) const ALL: u8 = DISTORTION | CHROMATIC_ABERRATION | VIGNETTING;

pub(crate) fn canon_level_focal(decoder: &dyn Decoder) -> Option<f32> {
    let FormatDump::Cr3(cr3) = decoder.format_dump() else {
        return None;
    };
    // Canon LevelInfo (0x4059), element 7, is the focal length in tenths of a millimeter.
    // The R6 Mark III can report the nominal 70 mm endpoint in regular EXIF at close focus.
    let info = cr3.filebox.moov.cr3desc?.cmt3.tiff;
    let tenths = info.get_entry(0x4059u16)?.value.get_i32(7).ok()??;
    (tenths > 0).then_some(tenths as f32 / 10.0)
}

static DATABASE_FILES: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/../../../src-tauri/lensfun_db");
static DATABASE: OnceLock<LensDatabase> = OnceLock::new();

fn database() -> &'static LensDatabase {
    DATABASE.get_or_init(|| {
        let mut combined = LensDatabase {
            lenses: Vec::new(),
            cameras: Vec::new(),
        };
        for file in DATABASE_FILES
            .files()
            .filter(|file| file.path().extension().is_some_and(|ext| ext == "xml"))
        {
            let Some(xml) = file.contents_utf8() else {
                continue;
            };
            match quick_xml::de::from_str::<LensDatabase>(xml) {
                Ok(mut part) => {
                    combined.cameras.append(&mut part.cameras);
                    combined.lenses.append(&mut part.lenses);
                }
                Err(error) => log::warn!(
                    "Could not read Lensfun profile {}: {error}",
                    file.path().display()
                ),
            }
        }
        combined
    })
}

#[derive(Clone, Default, serde::Serialize, serde::Deserialize)]
pub(crate) struct LensInspection {
    pub(crate) name: CString,
    pub(crate) focal: Option<f32>,
    pub(crate) range: Option<(f32, f32)>,
    pub(crate) profile: Option<LensProfile>,
}

impl LensInspection {
    pub(crate) fn available(&self) -> u8 {
        self.profile.map_or(0, available)
    }

    pub(crate) fn macro_calibration_focal(&self) -> Option<f32> {
        // This EF zoom can record 80 mm in its close-focus position. Reuse the
        // 70 mm endpoint of the matched lens and retain the recorded focal length.
        let (_, measured_max) = self.range?;
        (self.focal == Some(80.0) && measured_max == 70.0
            && self.name.as_c_str() == c"Canon EF 24-70mm f/4L IS USM")
            .then_some(measured_max)
    }

    pub(crate) fn from_metadata(
        metadata: &RawMetadata,
        measured_focal: Option<f32>,
    ) -> Self {
        let exif = &metadata.exif;
        let positive = |value: f32| (value.is_finite() && value > 0.0).then_some(value);
        let reported_lens = exif
            .lens_model
            .as_deref()
            .map(str::trim)
            .unwrap_or_default();
        let shot = Shot {
            make: metadata.make.clone(),
            model: metadata.model.clone(),
            lens_model: reported_lens.to_string(),
            focal: measured_focal.or_else(|| exif.focal_length.and_then(|r| positive(r.as_f32()))),
            aperture: exif.fnumber.and_then(|r| positive(r.as_f32())).or_else(|| {
                exif.aperture_value
                    .and_then(|r| positive(2f32.powf(r.as_f32() / 2.0)))
            }),
            distance: exif.subject_distance.and_then(|r| positive(r.as_f32())),
        };
        Self::from_shot(shot)
    }

    fn from_shot(mut shot: Shot) -> Self {
        let resolved = calibrated_lens(database(), &shot);
        let name = resolved.map_or(shot.lens_model.clone(), |(lens, _)| {
            lens.get_full_model_name()
        });
        let mut inspection = Self {
            name: CString::new(name.replace('\0', "")).unwrap_or_default(),
            focal: shot.focal,
            range: resolved.and_then(|(lens, _)| measured_range(lens)),
            profile: None,
        };
        shot.focal = inspection.macro_calibration_focal().or(shot.focal);
        inspection.profile = resolved.and_then(|(lens, crop)| calibrated_profile(lens, &shot, crop));
        inspection
    }
}

fn calibrated_lens<'a>(db: &'a LensDatabase, shot: &Shot) -> Option<(&'a Lens, f32)> {
    let camera_crop = db
        .camera_crop(&shot.make, &shot.model)
        .or_else(|| db.camera_crop(&shot.make, &format!("{} {}", shot.make, shot.model)))?;
    let reported = normalized_lens_name(&shot.lens_model);
    if reported.is_empty() {
        return None;
    }
    let lens = db
        .lenses
        .iter()
        .filter_map(|lens| {
            let maker = lens.get_maker();
            let matches = lens.model.iter().any(|model| {
                normalized_lens_name(&model.value) == reported
                    || normalized_lens_name(&strip_maker_prefix(&model.value, &maker)) == reported
            });
            let crop = crop_score(lens.calibration_crop(), Some(camera_crop))?;
            matches.then_some((lens, crop))
        })
        .max_by_key(|(lens, score)| (*score, lens.get_maker().eq_ignore_ascii_case(&shot.make)))?
        .0;
    Some((lens, camera_crop))
}

fn measured_range(lens: &Lens) -> Option<(f32, f32)> {
    lens.calibrations()
        .filter_map(measured_focal)
        .fold(None, extend_range)
}

fn calibrated_profile(lens: &Lens, shot: &Shot, camera_crop: f32) -> Option<LensProfile> {
    let focal = shot.focal?;
    let (lo, hi) = measured_range(lens)?;
    if !in_range(focal, lo, hi) {
        return None;
    }
    let covered = |kind: fn(&CalibrationElement) -> bool| {
        lens.calibrations()
            .filter(|c| kind(c))
            .filter_map(measured_focal)
            .fold(None, extend_range)
            .is_some_and(|(lo, hi)| in_range(focal, lo, hi))
    };
    let mut profile = lens.profile(shot, Some(camera_crop));
    if !covered(|c| matches!(c, CalibrationElement::Distortion(_))) {
        profile.distortion = None;
    }
    if !covered(|c| matches!(c, CalibrationElement::Tca(_))) {
        profile.tca = None;
    }
    if !covered(|c| matches!(c, CalibrationElement::Vignetting(_))) {
        profile.vignetting = None;
    }
    Some(profile)
}

fn normalized_lens_name(name: &str) -> String {
    name.chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

fn measured_focal(element: &CalibrationElement) -> Option<f32> {
    let focal = match element {
        CalibrationElement::Distortion(d) => {
            distortion_terms(d)?;
            d.focal
        }
        CalibrationElement::Tca(t) => {
            tca_terms(t)?;
            t.focal
        }
        CalibrationElement::Vignetting(v) if v.model == "pa" => v.focal,
        _ => return None,
    };
    (focal.is_finite() && focal > 0.0).then_some(focal)
}

fn extend_range(range: Option<(f32, f32)>, focal: f32) -> Option<(f32, f32)> {
    Some(range.map_or((focal, focal), |(lo, hi)| (lo.min(focal), hi.max(focal))))
}

fn in_range(focal: f32, lo: f32, hi: f32) -> bool {
    (lo - 0.01..=hi + 0.01).contains(&focal)
}

fn available(profile: LensProfile) -> u8 {
    (u8::from(profile.distortion.is_some()) * DISTORTION)
        | (u8::from(profile.tca.is_some()) * CHROMATIC_ABERRATION)
        | (u8::from(profile.vignetting.is_some()) * VIGNETTING)
}

pub(crate) struct LensWarp {
    available: u8,
    parameters: [f32; Self::LENGTH],
    half_size: [f64; 2],
    distortion: ([f64; 4], f64),
}

pub(crate) struct DistortionWarp {
    terms: [f32; 4],
    scale: f32,
    crop: f32,
}

impl DistortionWarp {
    pub(crate) fn source_point(&self, point: [f32; 2], center: [f32; 2]) -> [f32; 2] {
        let x = (point[0] - center[0]) / self.crop;
        let y = (point[1] - center[1]) / self.crop;
        let radius = x.hypot(y) * self.scale;
        let factor = radial_polynomial(f64::from(radius), self.terms.map(f64::from)) as f32;
        [center[0] + x * factor, center[1] + y * factor]
    }
}

impl LensWarp {
    pub(crate) const LENGTH: usize = 20;

    pub(crate) fn new(profile: LensProfile, width: u32, height: u32) -> Self {
        let (cx, cy) = (f64::from(width) / 2.0, f64::from(height) / 2.0);
        let radius = cx.hypot(cy);
        let tca_scale = profile.distortion_scale / radius;
        let (distortion, lens_scale) = profile.distortion.map_or(([0.0; 4], 0.0), |d| {
            normalize_distortion(&d, tca_scale, 1.0)
        });
        let crop = profile.distortion.map_or(1.0, |_| {
            auto_crop_scale(cx, cy, f64::INFINITY, false, |r| radial_polynomial(r * lens_scale, distortion))
        });
        let [r, b, cr, cb, br, bb] = profile.tca.unwrap_or([1.0, 1.0, 0.0, 0.0, 0.0, 0.0]);
        let [v1, v2, v3] = profile.vignetting.unwrap_or_default();
        let [k1, k2, k3, k4] = distortion;
        Self {
            available: available(profile),
            half_size: [cx, cy],
            distortion: (distortion, lens_scale),
            parameters: [
                0.0,
                lens_scale as f32,
                tca_scale as f32,
                (profile.vignetting_scale / radius) as f32,
                k1 as f32,
                k2 as f32,
                k3 as f32,
                k4 as f32,
                r as f32,
                cr as f32,
                br as f32,
                crop,
                b as f32,
                cb as f32,
                bb as f32,
                0.0,
                v1 as f32,
                v2 as f32,
                v3 as f32,
                1.0,
            ],
        }
    }

    pub(crate) fn for_edit(&self, selected: u8, distortion: f32, vignetting: f32) -> [f32; Self::LENGTH] {
        let mut parameters = self.parameters;
        let mut flags = selected & self.available;
        if let Some(warp) = self.distortion_for_edit(flags, distortion) {
            parameters[1] = warp.scale;
            parameters[4..8].copy_from_slice(&warp.terms);
            parameters[11] = warp.crop;
        } else {
            flags &= !DISTORTION;
        }
        let vignette_strength = 1.0 + vignetting / 100.0;
        if vignette_strength == 0.0 {
            flags &= !VIGNETTING;
        }
        parameters[0] = f32::from(flags);
        parameters[19] = vignette_strength;
        parameters
    }

    pub(crate) fn distortion_for_edit(&self, selected: u8, adjustment: f32) -> Option<DistortionWarp> {
        if selected & self.available & DISTORTION == 0 || adjustment <= -100.0 {
            return None;
        }
        let (terms, scale) = self.distortion;
        let [cx, cy] = self.half_size;
        let amount = 1.0 + f64::from(adjustment) / 100.0;
        let terms = terms.map(|term| term * amount);
        let crop = if adjustment == 0.0 {
            self.parameters[11]
        } else {
            auto_crop_scale(cx, cy, f64::INFINITY, false, |radius| radial_polynomial(radius * scale, terms))
        };
        Some(DistortionWarp { terms: terms.map(|term| term as f32), scale: scale as f32, crop })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strength_adjustments_keep_distortion_crop_and_source_coordinates_in_sync() {
        let profile = LensProfile {
            distortion: Some([1.0, 0.0, 0.10, 0.0, 0.0, 0.0, 0.0]),
            gain_map: None,
            tca: Some([1.001, 0.999, 0.0, 0.0, 0.0, 0.0]),
            vignetting: Some([-0.25, 0.0, 0.0]),
            distortion_scale: 1.0,
            vignetting_scale: 1.0,
        };
        let lens = LensWarp::new(profile, 6000, 4000);
        let center = [3000.0, 2000.0];
        let corner = [5999.0, 3999.0];
        let mut previous_crop = 1.0;
        for offset in [-50.0, 0.0, 100.0] {
            let parameters = lens.for_edit(ALL, offset, -50.0);
            let cpu = lens.distortion_for_edit(ALL, offset).unwrap();
            assert_eq!(parameters[11], cpu.crop);
            assert!(cpu.crop > previous_crop);
            previous_crop = cpu.crop;
            let [x, y] = cpu.source_point(corner, center);
            assert!(x < 6000.0 && y < 4000.0);
        }
        assert!(lens.distortion_for_edit(ALL, -100.0).is_none());
        assert_eq!(lens.for_edit(ALL, -100.0, -100.0)[0], f32::from(CHROMATIC_ABERRATION));
    }

    #[test]
    fn canon_ef_24_70_macro_uses_the_matched_70_mm_profile() {
        let mut shot = Shot {
            make: "Canon".into(),
            model: "EOS R6 Mark III".into(),
            lens_model: "EF 24-70mm f/4L IS USM".into(),
            focal: Some(70.0),
            aperture: Some(5.6),
            distance: Some(0.25),
        };
        let normal = LensInspection::from_shot(shot.clone());
        shot.focal = Some(80.0);
        let close = LensInspection::from_shot(shot.clone());
        assert_eq!(close.focal, Some(80.0));
        assert_eq!(close.macro_calibration_focal(), Some(70.0));
        assert_eq!(close.available(), ALL);
        assert_eq!(close.profile, normal.profile);

        shot.focal = Some(81.0);
        assert_eq!(LensInspection::from_shot(shot.clone()).available(), 0);
        shot.focal = Some(80.0);
        shot.lens_model = "EF 24-70mm f/2.8L II USM".into();
        let other = LensInspection::from_shot(shot);
        assert_eq!(other.range, Some((24.0, 70.0)));
        assert_eq!(other.available(), 0);
    }
}
