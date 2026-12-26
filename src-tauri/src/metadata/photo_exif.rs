use std::path::Path;

use little_exif::exif_tag::ExifTag;
use little_exif::ifd::ExifTagGroup;
use little_exif::metadata::Metadata;
use little_exif::rational::{iR64, uR64};
use rawler::decoders::RawMetadata;
use rawler::exif::ExifGPS;

use super::tiff_metadata::is_structural_tag;

const MAX_COPIED_EXIF_BYTES: usize = 48 * 1024;

pub(crate) fn copy_full_exif_from_source(
    metadata: &mut Metadata,
    original_path: &Path,
    strip_gps: bool,
) -> bool {
    let Ok(source_metadata) = Metadata::new_from_path(original_path) else {
        return false;
    };

    let mut copied_any = false;
    let mut remaining_bytes = MAX_COPIED_EXIF_BYTES;
    for ifd in source_metadata.get_ifds() {
        if ifd.get_generic_ifd_nr() != 0 {
            continue;
        }
        if strip_gps && ifd.get_ifd_type() == ExifTagGroup::GPS {
            continue;
        }
        for tag in ifd.get_tags() {
            let tag_bytes = tag.value_as_u8_vec(&source_metadata.get_endian()).len();
            if !tag.is_writable()
                || is_structural_tag(tag.as_u16())
                || tag_bytes > remaining_bytes
            {
                continue;
            }
            remaining_bytes -= tag_bytes;
            metadata.set_tag(tag.clone());
            copied_any = true;
        }
    }
    copied_any
}

pub(crate) fn set_iso(
    metadata: &mut Metadata,
    iso: u32,
    sensitivity_type: Option<u16>,
    recommended_exposure_index: Option<u32>,
) {
    metadata.set_tag(ExifTag::ISO(vec![iso.min(u16::MAX as u32) as u16]));
    if let Some(sensitivity_type) = sensitivity_type {
        metadata.set_tag(ExifTag::SensitivityType(vec![sensitivity_type]));
    }
    if iso > u16::MAX as u32 || recommended_exposure_index.is_some() {
        metadata.set_tag(ExifTag::RecommendedExposureIndex(vec![
            recommended_exposure_index.unwrap_or(iso),
        ]));
    }
    if iso > u16::MAX as u32 {
        metadata.set_tag(ExifTag::ISOSpeed(vec![iso]));
    }
}

pub(crate) fn apply_exif_from_rawler(metadata: &mut Metadata, meta: &RawMetadata) {
    if !meta.make.is_empty() {
        metadata.set_tag(ExifTag::Make(meta.make.clone()));
    }
    if !meta.model.is_empty() {
        metadata.set_tag(ExifTag::Model(meta.model.clone()));
    }
    let exif = &meta.exif;
    if let Some(artist) = &exif.artist {
        metadata.set_tag(ExifTag::Artist(artist.clone()));
    }
    if let Some(copyright) = &exif.copyright {
        metadata.set_tag(ExifTag::Copyright(copyright.clone()));
    }
    if let Some(dt) = &exif.modify_date {
        metadata.set_tag(ExifTag::ModifyDate(dt.clone()));
    }
    if let Some(dt) = &exif.date_time_original {
        metadata.set_tag(ExifTag::DateTimeOriginal(dt.clone()));
    }
    if let Some(dt) = &exif.create_date {
        metadata.set_tag(ExifTag::CreateDate(dt.clone()));
    }
    if let Some(offset) = &exif.offset_time {
        metadata.set_tag(ExifTag::OffsetTime(offset.clone()));
    }
    if let Some(offset) = &exif.offset_time_original {
        metadata.set_tag(ExifTag::OffsetTimeOriginal(offset.clone()));
    }
    if let Some(offset) = &exif.offset_time_digitized {
        metadata.set_tag(ExifTag::OffsetTimeDigitized(offset.clone()));
    }
    if let Some(sub_sec) = &exif.sub_sec_time {
        metadata.set_tag(ExifTag::SubSecTime(sub_sec.clone()));
    }
    if let Some(sub_sec) = &exif.sub_sec_time_original {
        metadata.set_tag(ExifTag::SubSecTimeOriginal(sub_sec.clone()));
    }
    if let Some(sub_sec) = &exif.sub_sec_time_digitized {
        metadata.set_tag(ExifTag::SubSecTimeDigitized(sub_sec.clone()));
    }
    if let Some(lens_make) = &exif.lens_make {
        metadata.set_tag(ExifTag::LensMake(lens_make.clone()));
    }
    if let Some(lens_model) = &exif.lens_model {
        metadata.set_tag(ExifTag::LensModel(lens_model.clone()));
    }
    if let Some(lens_spec) = exif.lens_spec {
        metadata.set_tag(ExifTag::LensInfo(lens_spec.map(rawler_to_ur64).to_vec()));
    }
    if let Some(f) = exif.fnumber {
        metadata.set_tag(ExifTag::FNumber(vec![rawler_to_ur64(f)]));
    }
    if let Some(a) = exif.aperture_value {
        metadata.set_tag(ExifTag::ApertureValue(vec![rawler_to_ur64(a)]));
    }
    if let Some(t) = exif.exposure_time {
        metadata.set_tag(ExifTag::ExposureTime(vec![rawler_to_ur64(t)]));
    }
    if let Some(s) = exif.shutter_speed_value {
        metadata.set_tag(ExifTag::ShutterSpeedValue(vec![rawler_to_ir64(s)]));
    }
    if let Some(fl) = exif.focal_length {
        metadata.set_tag(ExifTag::FocalLength(vec![rawler_to_ur64(fl)]));
    }
    if let Some(iso) = exif.iso_speed {
        set_iso(
            metadata,
            iso,
            exif.sensitivity_type,
            exif.recommended_exposure_index,
        );
    } else if let Some(iso) = exif.iso_speed_ratings {
        set_iso(
            metadata,
            iso as u32,
            exif.sensitivity_type,
            exif.recommended_exposure_index,
        );
    } else if let Some(recommended) = exif.recommended_exposure_index {
        set_iso(
            metadata,
            recommended,
            exif.sensitivity_type,
            Some(recommended),
        );
    }
    if let Some(ev) = exif.exposure_bias {
        metadata.set_tag(ExifTag::ExposureCompensation(vec![rawler_to_ir64(ev)]));
    }
    if let Some(flash) = exif.flash {
        metadata.set_tag(ExifTag::Flash(vec![flash]));
    }
    if let Some(metering) = exif.metering_mode {
        metadata.set_tag(ExifTag::MeteringMode(vec![metering]));
    }
    if let Some(wb) = exif.white_balance {
        metadata.set_tag(ExifTag::WhiteBalance(vec![wb]));
    }
    if let Some(prog) = exif.exposure_program {
        metadata.set_tag(ExifTag::ExposureProgram(vec![prog]));
    }
}

pub(crate) fn apply_gps_from_rawler(metadata: &mut Metadata, gps: ExifGPS) {
    if let Some(lat) = gps.gps_latitude {
        metadata.set_tag(ExifTag::GPSLatitude(lat.map(rawler_to_ur64).to_vec()));
    }
    if let Some(lat_ref) = gps.gps_latitude_ref {
        metadata.set_tag(ExifTag::GPSLatitudeRef(lat_ref));
    }
    if let Some(lon) = gps.gps_longitude {
        metadata.set_tag(ExifTag::GPSLongitude(lon.map(rawler_to_ur64).to_vec()));
    }
    if let Some(lon_ref) = gps.gps_longitude_ref {
        metadata.set_tag(ExifTag::GPSLongitudeRef(lon_ref));
    }
    if let Some(alt) = gps.gps_altitude {
        metadata.set_tag(ExifTag::GPSAltitude(vec![rawler_to_ur64(alt)]));
    }
    if let Some(alt_ref) = gps.gps_altitude_ref {
        metadata.set_tag(ExifTag::GPSAltitudeRef(vec![alt_ref]));
    }
}

fn rawler_to_ur64(val: rawler::formats::tiff::Rational) -> uR64 {
    uR64 {
        nominator: val.n,
        denominator: val.d,
    }
}

fn rawler_to_ir64(val: rawler::formats::tiff::SRational) -> iR64 {
    iR64 {
        nominator: val.n,
        denominator: val.d,
    }
}
