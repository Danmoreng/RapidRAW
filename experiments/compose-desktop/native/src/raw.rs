use std::cell::RefCell;
use std::ffi::{CStr, CString, c_char, c_int};
use std::fs;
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
use rawler::decoders::{Orientation, RawDecodeParams};
use rawler::rawsource::RawSource;
use rayon::prelude::*;

use crate::decode::as_shot_metadata::AsShot;
use crate::decode::baseline_exposure::BaselineOptions;
use crate::decode::orientation::apply_orientation;
use crate::decode::raw_processing::{develop_raw_image, extract_embedded_preview, read_as_shot};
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
    lens: LensInspection,
}

pub(crate) type DecodeRequest = Arc<AtomicUsize>;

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
        let bytes = fs::read(Path::new(unsafe { ffi_string(path)? }))
            .context("Could not read RAW thumbnail source.")?;
        let source = RawSource::new_from_shared_vec(Arc::new(bytes));
        let reduced = catch_unwind(AssertUnwindSafe(|| {
            let decoder = rawler::get_decoder(&source).ok()?;
            let params = RawDecodeParams::default();
            let image = decoder.preview_image(&source, &params).ok()??;
            let orientation = decoder.raw_metadata(&source, &params).ok()?.exif.orientation
                .map(Orientation::from_u16).unwrap_or(Orientation::Normal);
            Some(apply_orientation(image, orientation))
        })).ok().flatten();
        let embedded = reduced.or_else(|| extract_embedded_preview(source.buf()))
            .context("No embedded RAW preview.")?;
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

pub(crate) fn develop_file(
    path: &Path,
    cancel: Option<(DecodeRequest, usize)>,
) -> Result<(image::Rgb32FImage, SourceColor, LensInspection)> {
    let bytes = fs::read(path).context("Could not read RAW source.")?;
    let image = develop_raw_image(&bytes, false, 2.5, "auto".into(), 0.5, 0.35, true, cancel)
        .context("RapidRAW could not develop the RAW sensor data.")?;
    let as_shot = catch_unwind(AssertUnwindSafe(|| read_as_shot(&bytes)))
        .ok()
        .flatten()
        .unwrap_or_else(AsShot::reference);
    let baseline = as_shot.exposure.compensation(BaselineOptions {
        baseline_exposure: Some(0.7),
        compensate_highlight_preservation: true,
    });
    let (canon_r6m3, lens) = catch_unwind(AssertUnwindSafe(|| -> rawler::Result<_> {
        let source = RawSource::new_from_slice(&bytes);
        let decoder = rawler::get_decoder(&source)?;
        let metadata = decoder.raw_metadata(&source, &Default::default())?;
        let canon_r6m3 = metadata.make == "Canon" && metadata.model == "EOS R6 Mark III";
        let measured = canon_r6m3.then(|| canon_level_focal(decoder.as_ref())).flatten();
        Ok((canon_r6m3, LensInspection::from_metadata(&metadata, measured)))
    })).ok().and_then(Result::ok).unwrap_or_default();
    Ok((
        image.into_rgb32f(),
        SourceColor { white_balance: as_shot.white_balance, baseline, canon_r6m3, lens: lens.profile },
        lens,
    ))
}

pub(crate) fn read_sensor(path: &Path, cancel: Option<(DecodeRequest, usize)>) -> Result<RawFrame> {
    let start = Instant::now();
    let (buffer, color, lens) = develop_file(path, cancel.clone())?;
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
            "decoded_raw: RapidRAW/Rawler CPU development {width}x{height}, {:.0} ms",
            start.elapsed().as_secs_f64() * 1000.0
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
    ffi_result(ptr::null_mut(), || {
        let path = Path::new(unsafe { ffi_string(path)? });
        let cancel = (!request.is_null()).then(|| (unsafe { Arc::clone(&*request) }, generation));
        let image = read_sensor(path, cancel)?;
        Ok(Box::into_raw(Box::new(image)))
    })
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
    let lens = &unsafe { &*frame }.lens;
    let (lo, hi) = lens.range.unwrap_or_default();
    unsafe { *values = [lens.focal.unwrap_or_default(), lo, hi] };
    i32::from(lens.available())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_release(frame: *mut RawFrame) {
    drop(unsafe { Box::from_raw(frame) });
}
