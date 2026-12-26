use crate::decode::baseline_exposure::is_nikon_adobe_rgb;
use crate::decode::orientation::apply_orientation;
use crate::render::color_space::{OutputColorSpace, srgb_encode};
use exif::{Exif, Tag};
use image::DynamicImage;
use rawler::Orientation;
use rayon::prelude::*;
use std::collections::HashMap;
use std::io::Cursor;
use std::panic;

pub const UNCALIBRATED: u16 = 0xFFFF;

fn is_tiff(file_bytes: &[u8]) -> bool {
    file_bytes.starts_with(b"II*\0") || file_bytes.starts_with(b"MM\0*")
}

pub fn read_exif(file_bytes: &[u8]) -> Option<Exif> {
    let exifreader = exif::Reader::new();
    if is_tiff(file_bytes) {
        let mut len = 64 * 1024;
        while len < file_bytes.len() && len <= 16 * 1024 * 1024 {
            if let Ok(exif) = exifreader.read_raw(file_bytes[..len].to_vec()) {
                return Some(exif);
            }
            len *= 4;
        }
    }
    exifreader
        .read_from_container(&mut Cursor::new(file_bytes))
        .ok()
}

pub(super) fn exif_orientation(exif: Option<&exif::Exif>) -> Option<Orientation> {
    exif.and_then(|exif| {
        exif.get_field(Tag::Orientation, exif::In::PRIMARY)?
            .value
            .get_uint(0)
    })
    .and_then(|orientation| Orientation::from_u16(orientation as u16))
}

fn is_uncalibrated(exif: &exif::Exif) -> bool {
    exif.get_field(Tag::ColorSpace, exif::In::PRIMARY)
        .and_then(|f| f.value.get_uint(0))
        == Some(UNCALIBRATED as u32)
}

pub fn is_exif_adobe_rgb(exif: &exif::Exif) -> bool {
    let interop_r03 = exif
        .get_field(Tag::InteroperabilityIndex, exif::In::PRIMARY)
        .is_some_and(|f| f.display_value().to_string().contains("R03"));
    is_uncalibrated(exif) && interop_r03
}

fn largest_tiff_jpeg_preview(buf: &[u8]) -> Option<DynamicImage> {
    let le = match buf.get(..4)? {
        [0x49, 0x49, 0x2A, 0x00] => true,
        [0x4D, 0x4D, 0x00, 0x2A] => false,
        _ => return None,
    };
    let rd16 = |o: usize| -> Option<u64> {
        let b: [u8; 2] = buf.get(o..o + 2)?.try_into().ok()?;
        Some(if le {
            u16::from_le_bytes(b)
        } else {
            u16::from_be_bytes(b)
        } as u64)
    };
    let rd32 = |o: usize| -> Option<u64> {
        let b: [u8; 4] = buf.get(o..o + 4)?.try_into().ok()?;
        Some(if le {
            u32::from_le_bytes(b)
        } else {
            u32::from_be_bytes(b)
        } as u64)
    };

    let mut candidates: Vec<(u64, u64)> = Vec::new();
    let mut queue: Vec<u64> = vec![rd32(4)?];
    let mut seen = HashMap::new();

    while let Some(ifd) = queue.pop() {
        if seen.insert(ifd, ()).is_some() || seen.len() > 64 {
            continue;
        }
        let Some(n) = rd16(ifd as usize) else {
            continue;
        };

        let mut compression: u64 = 0;
        let mut strip: Option<(u64, u64)> = None;
        let mut old_jpeg: Option<(u64, u64)> = None;

        for i in 0..n {
            let e = ifd as usize + 2 + (i as usize) * 12;
            let (Some(tag), Some(count), Some(val)) = (rd16(e), rd32(e + 4), rd32(e + 8)) else {
                continue;
            };
            match tag {
                259 => compression = val,
                273 if count == 1 => strip = Some((val, strip.map_or(0, |s| s.1))),
                279 if count == 1 => strip = strip.map(|s| (s.0, val)).or(Some((0, val))),
                513 => old_jpeg = Some((val, old_jpeg.map_or(0, |s| s.1))),
                514 => old_jpeg = old_jpeg.map(|s| (s.0, val)).or(Some((0, val))),
                330 => {
                    if count == 1 {
                        queue.push(val);
                    } else {
                        for j in 0..count.min(8) {
                            if let Some(p) = rd32(val as usize + (j as usize) * 4) {
                                queue.push(p);
                            }
                        }
                    }
                }
                _ => {}
            }
        }

        if matches!(compression, 6 | 7)
            && let Some(s) = strip
        {
            candidates.push(s);
        }
        if let Some(oj) = old_jpeg {
            candidates.push(oj);
        }
        if let Some(next) = rd32(ifd as usize + 2 + (n as usize) * 12)
            && next != 0
        {
            queue.push(next);
        }
    }

    candidates.sort_by_key(|&(_, len)| std::cmp::Reverse(len));

    for (off, len) in candidates {
        if let Some(bytes) = buf.get(off as usize..(off + len) as usize)
            && let Ok(img) = image::load_from_memory_with_format(bytes, image::ImageFormat::Jpeg)
        {
            return Some(img);
        }
    }

    None
}

fn tiff_embedded_preview(bytes: &[u8]) -> Option<DynamicImage> {
    let img = largest_tiff_jpeg_preview(bytes)?;
    let Some(exif) = read_exif(bytes) else {
        return Some(img);
    };
    let img = preview_to_srgb(img, &exif, bytes);
    Some(match exif_orientation(Some(&exif)) {
        Some(orientation) => apply_orientation(img, orientation),
        None => img,
    })
}

fn preview_to_srgb(preview: DynamicImage, exif: &exif::Exif, file_bytes: &[u8]) -> DynamicImage {
    const DNG_VERSION: Tag = Tag(exif::Context::Tiff, 50706);
    let is_dng = exif.get_field(DNG_VERSION, exif::In::PRIMARY).is_some();
    let is_nikon = exif
        .get_field(Tag::Make, exif::In::PRIMARY)
        .is_some_and(|make| make.display_value().to_string().contains("NIKON"));
    let is_adobe_rgb = is_uncalibrated(exif) || is_nikon && is_nikon_adobe_rgb(file_bytes);
    if is_dng || !is_adobe_rgb {
        return preview;
    }
    adobe_rgb_to_srgb(preview)
}

pub fn adobe_rgb_to_srgb(image: DynamicImage) -> DynamicImage {
    let to_linear_srgb = OutputColorSpace::AdobeRgb.linear_srgb_decoder();
    let mut rgb = image.into_rgb8();
    rgb.as_chunks_mut::<3>().0.par_iter_mut().for_each(|pixel| {
        *pixel =
            to_linear_srgb(*pixel).map(|c| (srgb_encode(c.clamp(0.0, 1.0)) * 255.0).round() as u8);
    });
    DynamicImage::ImageRgb8(rgb)
}

fn find_embedded_jpeg<'a>(
    exif: &'a exif::Exif,
    file_bytes: &'a [u8],
    ifd: exif::In,
) -> Option<&'a [u8]> {
    let offset = exif
        .get_field(Tag::JPEGInterchangeFormat, ifd)?
        .value
        .get_uint(0)? as usize;
    let len = exif
        .get_field(Tag::JPEGInterchangeFormatLength, ifd)?
        .value
        .get_uint(0)? as usize;
    let tiff = if is_tiff(file_bytes) {
        file_bytes
    } else {
        exif.buf()
    };
    tiff.get(offset..offset + len)
}

fn exif_embedded_preview(exif: &exif::Exif, file_bytes: &[u8]) -> Option<DynamicImage> {
    let (jpeg_bytes, ifd) = find_embedded_jpeg(exif, file_bytes, exif::In::PRIMARY)
        .map(|b| (b, exif::In::PRIMARY))
        .or_else(|| {
            find_embedded_jpeg(exif, file_bytes, exif::In::THUMBNAIL)
                .map(|b| (b, exif::In::THUMBNAIL))
        })?;

    let img = image::load_from_memory_with_format(jpeg_bytes, image::ImageFormat::Jpeg).ok()?;

    let orientation = exif
        .get_field(Tag::Orientation, ifd)
        .and_then(|f| f.value.get_uint(0))
        .and_then(|orientation| Orientation::from_u16(orientation as u16))
        .unwrap_or(Orientation::Normal);

    Some(apply_orientation(
        preview_to_srgb(img, exif, file_bytes),
        orientation,
    ))
}

pub fn embedded_raw_preview(bytes: &[u8], path: &str, min_size: u32) -> Option<DynamicImage> {
    let large_enough = |preview: &DynamicImage| preview.width().max(preview.height()) >= min_size;

    match read_exif(bytes) {
        Some(exif) => exif_embedded_preview(&exif, bytes)
            .filter(large_enough)
            .or_else(|| tiff_embedded_preview(bytes).filter(large_enough)),
        None => safe_embedded_preview_fallback(bytes, path, min_size).filter(large_enough),
    }
}

fn embedded_preview_fallback(bytes: &[u8], min_size: u32) -> Option<DynamicImage> {
    tiff_embedded_preview(bytes)
        .or_else(|| crate::decode::raw_processing::extract_embedded_preview(bytes, min_size))
}

pub(super) fn safe_embedded_preview_fallback(
    bytes: &[u8],
    path: &str,
    min_size: u32,
) -> Option<DynamicImage> {
    match panic::catch_unwind(panic::AssertUnwindSafe(|| {
        embedded_preview_fallback(bytes, min_size)
    })) {
        Ok(preview) => preview,
        Err(_) => {
            log::warn!("Embedded RAW preview extraction panicked for '{}'", path);
            None
        }
    }
}
