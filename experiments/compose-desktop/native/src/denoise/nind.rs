use std::{
    ffi::{c_char, c_int},
    path::PathBuf,
    sync::Mutex,
};

use anyhow::{Context, Result};
use image::Rgb32FImage;

use crate::{
    ai::models::ModelSession,
    photo_models,
    raw::{ffi_result, ffi_string},
    semantic::provider::{InferenceContext, Options, Preference},
};

const MODEL: &str = "nind_denoise_utnet_684.onnx";

#[derive(Clone)]
struct Configuration {
    directory: PathBuf,
    runtime: PathBuf,
    options: String,
}

static CONFIG: Mutex<Option<Configuration>> = Mutex::new(None);

#[unsafe(no_mangle)]
unsafe extern "C" fn nind_configure(
    directory: *const c_char,
    runtime: *const c_char,
    options: *const c_char,
) -> c_int {
    ffi_result(1, || {
        let configuration = if directory.is_null() {
            None
        } else {
            Some(Configuration {
                directory: PathBuf::from(unsafe { ffi_string(directory)? }),
                runtime: PathBuf::from(unsafe { ffi_string(runtime)? }),
                options: unsafe { ffi_string(options)? }.to_owned(),
            })
        };
        *CONFIG.lock().unwrap() = configuration;
        Ok(0)
    })
}

pub(super) fn filter(
    image: &Rgb32FImage,
    prefer_gpu: bool,
    check_cancel: &(impl Fn() -> Result<()> + Sync),
    progress: &(impl Fn(f32) + Sync),
    on_fallback: &impl Fn(),
) -> Result<Rgb32FImage> {
    let config = CONFIG
        .lock()
        .unwrap()
        .clone()
        .context("Install the NIND model in Settings to use this recipe.")?;
    let directory = config
        .directory
        .canonicalize()
        .context("The NIND model folder is missing.")?;
    photo_models::verify(&directory, photo_models::NIND)?;
    let options = if prefer_gpu {
        serde_json::from_str(&config.options)?
    } else {
        Options::cpu()
    };
    let mut context = InferenceContext::open(&config.runtime, options)?;
    let model = directory.join(MODEL);
    let run = |context: &InferenceContext| -> Result<Rgb32FImage> {
        check_cancel()?;
        let session = Mutex::new(ModelSession(context.session(&model, "nind", None)?));
        let result =
            super::tiling::run_ai_denoise(image, &session, check_cancel, &|fraction| {
                progress(0.06 + 0.82 * fraction);
                true
            });
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() && result.is_ok() {
            eprintln!(
                "NIND inference: {:?} {:?}",
                context.status().active,
                context.status().device
            );
        }
        result
    };
    if prefer_gpu && context.status().fallback.is_some() {
        on_fallback();
    }
    let mut output = match run(&context) {
        Err(failure) if context.status().active != Preference::Cpu => {
            check_cancel()?;
            eprintln!("NIND GPU fallback to CPU: {failure:#}");
            on_fallback();
            context.fall_back(&failure);
            run(&context).context("NIND also failed on the CPU.")?
        }
        result => result?,
    };
    check_cancel()?;
    progress(0.90);
    super::grid::remove_tile_grid(&mut output);
    Ok(output)
}
