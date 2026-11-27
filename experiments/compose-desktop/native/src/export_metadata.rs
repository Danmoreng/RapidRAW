use std::ffi::{c_char, c_int};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;

use anyhow::{Result, ensure};
use little_exif::exif_tag::ExifTag;
use little_exif::metadata::Metadata;
use rawler::decoders::RawMetadata;
use rawler::rawsource::RawSource;

use crate::photo_exif::{
    apply_exif_from_rawler, apply_gps_from_rawler, copy_full_exif_from_source,
};
use crate::raw::{ffi_result, ffi_string};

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

    pub(crate) fn collect(self, path: &Path, dimensions: [u32; 2]) -> Option<Metadata> {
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
        metadata.set_tag(ExifTag::ColorSpace(vec![1]));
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
        let mut bytes = [0; 20];
        if let Some(date) = capture_time(path) {
            let time = date.as_bytes();
            if time.len() >= 19 && time[..19].is_ascii() {
                bytes[..19].copy_from_slice(&time[..19]);
            }
        }
        unsafe { *output = bytes };
        Ok(0)
    })
}
