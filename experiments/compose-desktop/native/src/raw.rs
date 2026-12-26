use std::cell::RefCell;
use std::ffi::{CStr, CString, c_char, c_int};
use std::fs::{self, File};
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::sync::{
    Arc,
    atomic::{AtomicUsize, Ordering},
};
use std::time::Instant;

use anyhow::{Context, Result, anyhow, ensure};
use half::f16;
use image::{DynamicImage, ImageFormat};
use rawler::decoders::{Orientation, RawDecodeParams};
use rawler::formats::bmff::Bmff;
use rawler::formats::tiff::{IFD, Value, reader::TiffReader};
use rawler::rawsource::RawSource;
use rawler::tags::ExifTag;
use rayon::prelude::*;

use crate::decode::as_shot_metadata::AsShot;
use crate::decode::baseline_exposure::BaselineOptions;
use crate::decode::demosaic::LensTca;
use crate::decode::orientation::apply_orientation;
use crate::decode::raw_processing::{develop_raw_image_with_lens_tca, extract_embedded_preview, read_as_shot};
use crate::lens::{LensInspection, canon_level_focal};
use crate::renderer::SourceColor;

thread_local! {
    static FFI_ERROR: RefCell<CString> = RefCell::new(c"".to_owned());
}

pub(crate) fn ffi_result<T>(failure: T, operation: impl FnOnce() -> Result<T>) -> T {
    let result = catch_unwind(AssertUnwindSafe(operation))
        .unwrap_or_else(|_| Err(anyhow!("Native image operation failed unexpectedly.")));
    match result {
        Ok(value) => value,
        Err(error) => {
            let message = error.to_string().replace('\0', "");
            FFI_ERROR.with(|last| *last.borrow_mut() = CString::new(message).unwrap_or_default());
            failure
        }
    }
}

#[unsafe(no_mangle)]
extern "C" fn image_error() -> *const c_char {
    FFI_ERROR.with(|error| error.borrow().as_ptr())
}

pub(crate) unsafe fn ffi_string<'a>(value: *const c_char) -> Result<&'a str> {
    if value.is_null() {
        return Err(anyhow!("A native string argument is missing."));
    }
    unsafe { CStr::from_ptr(value) }
        .to_str()
        .context("Expected a UTF-8 path or value.")
}

pub(crate) struct RawFrame {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<[f16; 4]>,
    pub color: SourceColor,
    pub lens: LensInspection,
}

pub(crate) type DecodeRequest = Arc<AtomicUsize>;

fn read_reduced_cr3_preview(path: &Path) -> Option<DynamicImage> {
    if std::env::var("RAWLER_IGNORE_PREVIEWS")
        .ok()
        .and_then(|value| value.parse::<u32>().ok())
        == Some(1)
    {
        return None;
    }
    let mut file = BufReader::new(File::open(path).ok()?);
    let length = file.get_ref().metadata().ok()?.len();
    let bmff = Bmff::new(&mut file).ok()?.filebox;
    let canon = bmff.moov.cr3desc?;
    let orientation = [canon.cmt2.tiff.root_ifd(), canon.cmt1.tiff.root_ifd()]
        .into_iter()
        .find_map(cr3_orientation)
        .unwrap_or(Orientation::Normal);
    let preview = bmff.cr3preview?.prvw?;
    let size = u64::from(preview.jpeg_len);
    if size == 0 || size > 16 * 1024 * 1024 || preview.jpeg_offset.checked_add(size)? > length {
        return None;
    }
    file.seek(SeekFrom::Start(preview.jpeg_offset)).ok()?;
    let mut jpeg = vec![0; size as usize];
    file.read_exact(&mut jpeg).ok()?;
    let preview = image::load_from_memory_with_format(&jpeg, ImageFormat::Jpeg).ok()?;
    Some(apply_orientation(preview, orientation))
}

fn cr3_orientation(ifd: &IFD) -> Option<Orientation> {
    match &ifd.get_entry(ExifTag::Orientation)?.value {
        Value::Short(values) => values.first().copied().and_then(Orientation::from_u16),
        _ => None,
    }
}

fn read_legacy_raw_preview(path: &Path) -> Result<DynamicImage> {
    let bytes = fs::read(path).context("Could not read RAW thumbnail source.")?;
    let source = RawSource::new_from_shared_vec(Arc::new(bytes));
    let reduced = catch_unwind(AssertUnwindSafe(|| {
        let decoder = rawler::get_decoder(&source).ok()?;
        let params = RawDecodeParams::default();
        let image = decoder.preview_image(&source, &params).ok()??;
        let orientation = decoder
            .raw_metadata(&source, &params)
            .ok()?
            .exif
            .orientation
            .and_then(Orientation::from_u16)
            .unwrap_or(Orientation::Normal);
        Some(apply_orientation(image, orientation))
    }))
    .ok()
    .flatten();
    reduced
        .or_else(|| extract_embedded_preview(source.buf()))
        .context("No embedded RAW preview.")
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_thumbnail(
    path: *const c_char,
    pixels: *mut u8,
    length: usize,
    dimensions: *mut [u32; 2],
) -> c_int {
    ffi_result(1, || {
        const EDGE: u32 = 320;
        ensure!(
            !pixels.is_null() && !dimensions.is_null() && length >= (EDGE * EDGE * 3) as usize,
            "Invalid RAW thumbnail buffer."
        );
        let path = Path::new(unsafe { ffi_string(path)? });
        let reduced = catch_unwind(AssertUnwindSafe(|| read_reduced_cr3_preview(path)))
            .ok()
            .flatten();
        let embedded = reduced.map_or_else(|| read_legacy_raw_preview(path), Ok)?;
        let image = embedded.thumbnail(EDGE, EDGE).into_rgb8();
        let (width, height) = image.dimensions();
        let mut data = image.into_raw();
        // BufferedImage.TYPE_3BYTE_BGR on the JVM consumes this layout directly.
        for pixel in data.chunks_exact_mut(3) {
            pixel.swap(0, 2);
        }
        unsafe {
            ptr::copy_nonoverlapping(data.as_ptr(), pixels, data.len());
            *dimensions = [width, height];
        }
        Ok(0)
    })
}

pub(crate) fn read_lens_metadata(source: &RawSource) -> rawler::Result<(bool, LensInspection)> {
    let decoder = rawler::get_decoder(source)?;
    let metadata = decoder.raw_metadata(source, &Default::default())?;
    let canon_r6m3 = metadata.make == "Canon" && metadata.model == "EOS R6 Mark III";
    let measured = canon_r6m3.then(|| canon_level_focal(decoder.as_ref())).flatten();
    Ok((canon_r6m3, LensInspection::from_metadata(&metadata, measured)))
}

pub(crate) fn develop_file(
    path: &Path,
    cancel: Option<(DecodeRequest, usize)>,
    lens_ca: bool,
) -> Result<(image::Rgb32FImage, SourceColor, LensInspection)> {
    let bytes = fs::read(path).context("Could not read RAW source.")?;
    let (canon_r6m3, lens) = catch_unwind(AssertUnwindSafe(|| {
        let source = RawSource::new_from_slice(&bytes);
        read_lens_metadata(&source)
    })).ok().and_then(Result::ok).unwrap_or_default();
    let early_tca = lens.profile.filter(|_| lens_ca).and_then(|profile| {
        Some(LensTca::new(profile.tca?, profile.distortion_scale))
    });
    let (image, capture) = develop_raw_image_with_lens_tca(&bytes, false, 0.5, true, cancel, early_tca)
        .context("RapidRAW could not develop the RAW sensor data.")?;
    let as_shot = catch_unwind(AssertUnwindSafe(|| read_as_shot(&bytes)))
        .ok()
        .flatten()
        .unwrap_or_else(AsShot::reference);
    let baseline = as_shot.exposure.compensation(BaselineOptions {
        baseline_exposure: Some(0.7),
        compensate_highlight_preservation: true,
    });
    Ok((
        image.into_rgb32f(),
        SourceColor {
            white_balance: as_shot.white_balance,
            baseline,
            canon_r6m3,
            lens: lens.profile,
            lens_tca_applied: capture.lens_tca_applied,
        },
        lens,
    ))
}

pub(crate) fn read_sensor(path: &Path, cancel: Option<(DecodeRequest, usize)>, lens_ca: bool) -> Result<RawFrame> {
    let start = Instant::now();
    let (buffer, color, lens) = develop_file(path, cancel.clone(), lens_ca)?;
    let cancelled = || {
        cancel
            .as_ref()
            .is_some_and(|(tracker, generation)| tracker.load(Ordering::Acquire) != *generation)
    };
    if cancelled() {
        return Err(anyhow!("Load cancelled"));
    }
    let (width, height) = buffer.dimensions();
    let rgba = buffer
        .as_raw()
        .par_chunks_exact(3)
        .map(|p| {
            [
                f16::from_f32(p[0]),
                f16::from_f32(p[1]),
                f16::from_f32(p[2]),
                f16::ONE,
            ]
        })
        .collect();
    if cancelled() {
        return Err(anyhow!("Load cancelled"));
    }
    if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
        eprintln!(
            "decoded_raw: RapidRAW/Rawler development and RGBA packing {width}x{height}, {:.0} ms, Lensfun CA before color: {}",
            start.elapsed().as_secs_f64() * 1000.0,
            color.lens_tca_applied,
        );
    }
    Ok(RawFrame {
        width,
        height,
        rgba,
        color,
        lens,
    })
}

#[unsafe(no_mangle)]
extern "C" fn raw_request_create() -> *mut DecodeRequest {
    Box::into_raw(Box::new(Arc::new(AtomicUsize::new(0))))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_request_update(request: *const DecodeRequest, generation: usize) {
    unsafe { &*request }.store(generation, Ordering::Release);
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_request_destroy(request: *mut DecodeRequest) {
    drop(unsafe { Box::from_raw(request) });
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_load(
    path: *const c_char,
    request: *const DecodeRequest,
    generation: usize,
) -> *mut RawFrame {
    unsafe { raw_load_v2(path, request, generation, 0) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_load_v2(
    path: *const c_char,
    request: *const DecodeRequest,
    generation: usize,
    lens_ca: c_int,
) -> *mut RawFrame {
    ffi_result(ptr::null_mut(), || {
        let path = Path::new(unsafe { ffi_string(path)? });
        let cancel = (!request.is_null()).then(|| (unsafe { Arc::clone(&*request) }, generation));
        let image = read_sensor(path, cancel, lens_ca != 0)?;
        Ok(Box::into_raw(Box::new(image)))
    })
}

#[unsafe(no_mangle)]
extern "C" fn raw_lens_tca_applied(frame: &RawFrame) -> c_int {
    i32::from(frame.color.lens_tca_applied)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_width(frame: *const RawFrame) -> c_int {
    unsafe { &*frame }.width as c_int
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_height(frame: *const RawFrame) -> c_int {
    unsafe { &*frame }.height as c_int
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_has_canon_profiles(frame: *const RawFrame) -> c_int {
    i32::from(unsafe { &*frame }.color.canon_r6m3)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_lens_name(frame: *const RawFrame) -> *const c_char {
    unsafe { &*frame }.lens.name.as_ptr()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_lens_info(frame: *const RawFrame, values: *mut [f32; 3]) -> c_int {
    let frame = unsafe { &*frame };
    let lens = &frame.lens;
    let (lo, hi) = lens.range.unwrap_or_default();
    unsafe { *values = [lens.focal.unwrap_or_default(), lo, hi] };
    i32::from(lens.available())
}

#[unsafe(no_mangle)]
extern "C" fn raw_lens_calibration_focal(frame: &RawFrame) -> f32 {
    frame.lens.macro_calibration_focal().unwrap_or_default()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_release(frame: *mut RawFrame) {
    drop(unsafe { Box::from_raw(frame) });
}
