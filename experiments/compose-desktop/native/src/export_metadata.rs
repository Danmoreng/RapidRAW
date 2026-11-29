use std::ffi::{CString, c_char, c_int};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;

use anyhow::{Result, ensure};
use little_exif::exif_tag::ExifTag;
use little_exif::metadata::Metadata;
use rawler::decoders::RawMetadata;
use rawler::formats::tiff::Rational;
use rawler::rawsource::RawSource;

use crate::photo_exif::{
    apply_exif_from_rawler, apply_gps_from_rawler, copy_full_exif_from_source,
};
use crate::raw::{ffi_result, ffi_string};
use crate::render::color_space::OutputColorSpace;

#[derive(Default, Clone, Copy)]
pub(crate) enum ExportMetadata {
    #[default]
    None,
    Exif,
    ExifAndGps,
}

impl ExportMetadata {
    pub(crate) fn from_code(code: c_int) -> Result<Self> {
        Ok(match code {
            0 => Self::None,
            1 => Self::Exif,
            2 => Self::ExifAndGps,
            _ => anyhow::bail!("Invalid export metadata option."),
        })
    }

    pub(crate) fn collect(self, path: &Path, dimensions: [u32; 2], color_space: OutputColorSpace) -> Option<Metadata> {
        if matches!(self, Self::None) {
            return None;
        }
        let gps = matches!(self, Self::ExifAndGps);
        let mut metadata = Metadata::new();
        if is_cr3(path) {
            if let Some(raw) = read_cr3_metadata(path) {
                apply_exif_from_rawler(&mut metadata, &raw);
                if gps && let Some(position) = raw.exif.gps {
                    apply_gps_from_rawler(&mut metadata, position);
                }
            }
        } else {
            copy_full_exif_from_source(&mut metadata, path, !gps);
        }
        metadata.set_tag(ExifTag::Software("RapidRAW".to_owned()));
        metadata.set_tag(ExifTag::Orientation(vec![1]));
        metadata.set_tag(ExifTag::ColorSpace(vec![if color_space == OutputColorSpace::Srgb { 1 } else { 0xffff }]));
        metadata.set_tag(ExifTag::ExifVersion(b"0232".to_vec()));
        metadata.set_tag(ExifTag::ExifImageWidth(vec![dimensions[0]]));
        metadata.set_tag(ExifTag::ExifImageHeight(vec![dimensions[1]]));
        Some(metadata)
    }
}

pub(crate) fn is_cr3(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("cr3"))
}

fn read_cr3_metadata(path: &Path) -> Option<RawMetadata> {
    catch_unwind(AssertUnwindSafe(|| {
        let source = RawSource::new(path).ok()?;
        let decoder = rawler::get_decoder(&source).ok()?;
        decoder.raw_metadata(&source, &Default::default()).ok()
    }))
    .ok()
    .flatten()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_photo_details_json(path: *const c_char) -> *mut c_char {
    ffi_result(ptr::null_mut(), || {
        let path = Path::new(unsafe { ffi_string(path)? });
        let source = RawSource::new(path)?;
        let decoder = rawler::get_decoder(&source)?;
        let params = Default::default();
        let raw = decoder.raw_metadata(&source, &params)?;
        let embedded_xmp = decoder.xpacket(&source, &params).ok().flatten()
            .filter(|packet| packet.len() <= 2 * 1024 * 1024)
            .and_then(|packet| String::from_utf8(packet).ok());
        let coordinate = |values: Option<[Rational; 3]>, direction: Option<&str>, positive, negative, max| {
            let values = values?;
            let sign = match direction?.trim() {
                direction if direction.eq_ignore_ascii_case(positive) => 1.0,
                direction if direction.eq_ignore_ascii_case(negative) => -1.0,
                _ => return None,
            };
            if values.iter().any(|value| value.d == 0) {
                return None;
            }
            let [degrees, minutes, seconds] = values.map(|value| f64::from(value.n) / f64::from(value.d));
            let position = degrees + minutes / 60.0 + seconds / 3600.0;
            (position <= max && minutes < 60.0 && seconds < 60.0).then_some(sign * position)
        };
        let coordinates = raw.exif.gps.as_ref().and_then(|gps| Some([
            coordinate(gps.gps_latitude, gps.gps_latitude_ref.as_deref(), "N", "S", 90.0)?,
            coordinate(gps.gps_longitude, gps.gps_longitude_ref.as_deref(), "E", "W", 180.0)?,
        ]));
        let data = serde_json::json!({"exif": raw.exif, "coordinates": coordinates, "xmp": embedded_xmp});
        Ok(CString::new(serde_json::to_vec(&data)?)?.into_raw())
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_photo_details_free(value: *mut c_char) {
    if !value.is_null() {
        drop(unsafe { CString::from_raw(value) });
    }
}

fn capture_time(path: &Path) -> Option<String> {
    if is_cr3(path) {
        let exif = read_cr3_metadata(path)?.exif;
        return exif.date_time_original.or(exif.create_date);
    }
    let metadata = Metadata::new_from_path(path).ok()?;
    for key in [0x9003, 0x9004, 0x0132] {
        for tag in metadata.get_tag_by_hex(key, None) {
            match tag {
                ExifTag::DateTimeOriginal(date)
                | ExifTag::CreateDate(date)
                | ExifTag::ModifyDate(date) => {
                    return Some(date.clone());
                }
                _ => {}
            }
        }
    }
    None
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_capture_time(path: *const c_char, output: *mut [u8; 20]) -> c_int {
    ffi_result(1, || {
        ensure!(!output.is_null(), "Missing capture time output.");
        let path = Path::new(unsafe { ffi_string(path)? });
        unsafe { *output = exif_date_bytes(capture_time(path).as_deref()) };
        Ok(0)
    })
}

fn exif_date_bytes(date: Option<&str>) -> [u8; 20] {
    let mut bytes = [0; 20];
    if let Some(time) = date.and_then(|value| value.as_bytes().get(..19)) {
        if time.is_ascii() {
            bytes[..19].copy_from_slice(time);
        }
    }
    bytes
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_photo_metadata(
    path: *const c_char,
    date: *mut [u8; 20],
    values: *mut [f64; 4],
) -> c_int {
    unsafe { raw_photo_metadata_v2(path, date, values, ptr::null_mut()) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_photo_metadata_v2(
    path: *const c_char,
    date: *mut [u8; 20],
    values: *mut [f64; 4],
    camera: *mut [u8; 256],
) -> c_int {
    ffi_result(1, || {
        ensure!(!date.is_null() && !values.is_null(), "Missing photo metadata output.");
        let path = Path::new(unsafe { ffi_string(path)? });
        if !camera.is_null() {
            unsafe { *camera = [0; 256] };
        }
        if let Some(metadata) = read_cr3_metadata(path) {
            if !camera.is_null() {
                let key = format!("{}\n{}", metadata.make.trim(), metadata.model.trim());
                if key.len() < 256 {
                    unsafe { (&mut *camera)[..key.len()].copy_from_slice(key.as_bytes()) };
                }
            }
            let exif = metadata.exif;
            let ratio = |value: Option<Rational>| {
                value.filter(|r| r.d != 0).map_or(0.0, |r| f64::from(r.n) / f64::from(r.d))
            };
            unsafe {
                *date = exif_date_bytes(exif.date_time_original.as_deref().or(exif.create_date.as_deref()));
                *values = [
                    ratio(exif.exposure_time),
                    ratio(exif.fnumber),
                    f64::from(exif.iso_speed.or(exif.iso_speed_ratings.map(u32::from)).unwrap_or_default()),
                    ratio(exif.focal_length),
                ];
            }
        } else {
            unsafe {
                *date = [0; 20];
                *values = [0.0; 4];
            }
        }
        Ok(0)
    })
}
