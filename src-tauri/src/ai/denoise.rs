use crate::adjustments::capture_sharpening;
use crate::ai::base_cache::{BaseCache, CachedBase, entry_key, source_string};
use crate::ai::shake_reduction;
use crate::app::state::{AppState, LoadedImage};
use crate::render::adjustment_utils::is_effect_enabled;
use half::f16;
use image::{DynamicImage, GenericImageView, Rgb32FImage, imageops};
use rayon::prelude::*;
use std::borrow::Cow;
use std::path::Path;
use std::sync::{Arc, Mutex};
use tauri::Manager;

#[path = "denoise_post.rs"]
mod post;
pub use post::blend_into;
pub(crate) use post::{LOW_BLOCK, add_low_frequencies, block_means, restore_low_frequencies, restore_means};
#[path = "denoise_grid.rs"]
mod grid;
use grid::remove_tile_grid;
use post::restore_source;

const MODEL_TAG: &str = "nind-v7";
const BM3D_TAG: &str = "bm3d-v4";
const BM3D_INTENSITY: f32 = 0.15;

static CACHE: BaseCache = BaseCache::new(
    "ai_denoise",
    "rrdn",
    b"RRDN0003",
    b"RRDN0002",
    "ai-denoise",
    "AI denoise",
);

pub fn initialize_cache_dir(cache_dir: &Path) {
    CACHE.initialize_dir(cache_dir);
}

pub fn set_disk_cache_limit_gb(limit_gb: u32) {
    CACHE.set_disk_limit_gb(limit_gb);
}

pub fn is_enabled(adjustments: &serde_json::Value) -> bool {
    is_effect_enabled(adjustments, "noiseReduction", "aiDenoiseEnabled")
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum DenoiseMethod {
    Nind,
    Bm3d,
}

impl DenoiseMethod {
    const ALL: [Self; 2] = [Self::Nind, Self::Bm3d];

    pub fn from_adjustments(adjustments: &serde_json::Value) -> Self {
        match adjustments["aiDenoiseMethod"].as_str() {
            Some("bm3d") => Self::Bm3d,
            _ => Self::Nind,
        }
    }

    pub fn tag(self) -> &'static str {
        match self {
            Self::Nind => MODEL_TAG,
            Self::Bm3d => BM3D_TAG,
        }
    }
}

type Session = Arc<Mutex<ort::session::Session>>;

pub fn cache_epoch() -> u64 {
    CACHE.epoch()
}

fn key(source: &str, method: DenoiseMethod, steady: bool) -> String {
    let tag = shake_reduction::tag(method.tag(), steady);
    entry_key(source, &capture_sharpening::tag(&tag, source))
}

pub fn full_strength(path: &str, method: DenoiseMethod, steady: bool) -> Option<Arc<CachedBase>> {
    let source = source_string(path);
    CACHE.load(&key(&source, method, steady), &source)
}

pub fn blend_strength(adjustments: &serde_json::Value) -> (f32, f32) {
    let amount =
        (adjustments["aiDenoiseAmount"].as_f64().unwrap_or(100.0) as f32 / 100.0).clamp(0.0, 1.0);
    let detail =
        (adjustments["aiDenoiseDetail"].as_f64().unwrap_or(15.0) as f32 / 100.0).clamp(0.0, 1.0);
    (amount, detail)
}

pub fn apply_ai_denoise<'a>(
    base: &'a DynamicImage,
    path: &str,
    adjustments: &serde_json::Value,
    steady: bool,
) -> Cow<'a, DynamicImage> {
    if !is_enabled(adjustments) {
        return Cow::Borrowed(base);
    }

    let strength = blend_strength(adjustments);
    if strength.0 <= 0.0 {
        return Cow::Borrowed(base);
    }

    let method = DenoiseMethod::from_adjustments(adjustments);
    let Some(entry) = full_strength(path, method, steady) else {
        return Cow::Borrowed(base);
    };

    let (w, h) = base.dimensions();
    let resized: Option<Vec<f16>> = ((entry.width, entry.height) != (w, h)).then(|| {
        let resized = imageops::resize(&entry.to_rgb32f(), w, h, imageops::FilterType::Triangle);
        resized
            .as_raw()
            .par_iter()
            .map(|v| f16::from_f32(*v))
            .collect()
    });
    let denoised: &[f16] = resized.as_deref().unwrap_or(&entry.data);

    let mut out = base.to_rgb32f();
    blend_into(&mut out, denoised, strength);

    Cow::Owned(DynamicImage::ImageRgb32F(out))
}

fn run_denoiser(
    base: &DynamicImage,
    session: Option<&Session>,
    on_progress: &(dyn Fn(f32) -> bool + Sync),
) -> Result<Rgb32FImage, String> {
    let source = base.to_rgb32f();
    let mut output = match session {
        Some(session) => {
            let mut output = crate::ai::tiling::run_ai_denoise(
                &source, session, Some(crate::ai::models::DENOISE_OUTPUT), &|| Ok(()), on_progress,
            ).map_err(|e| e.to_string())?;
            remove_tile_grid(&mut output);
            output
        }
        None => crate::ai::bm3d::denoise(&source, BM3D_INTENSITY, on_progress)
            .ok_or("Denoise was cancelled")?,
    };

    restore_source(&mut output, &source);
    Ok(output)
}

async fn load_session(
    app_handle: tauri::AppHandle,
    method: DenoiseMethod,
) -> Result<Option<Session>, String> {
    if method != DenoiseMethod::Nind {
        return Ok(None);
    }
    let state = app_handle.state::<AppState>();
    crate::ai::models::get_or_init_denoise_model(&app_handle, &state.ai_state, &state.ai_init_lock)
        .await
        .map(Some)
        .map_err(|e| e.to_string())
}

pub fn ensure_generated(
    app_handle: &tauri::AppHandle,
    loaded_image: &LoadedImage,
    adjustments: &serde_json::Value,
) {
    if !is_enabled(adjustments) {
        return;
    }

    let path = loaded_image.path.clone();
    let steady = shake_reduction::is_enabled(adjustments);
    if shake_reduction::is_waiting(&path, steady) {
        return;
    }
    let source = source_string(&path);
    let method = DenoiseMethod::from_adjustments(adjustments);
    let Some(job) = CACHE.job(key(&source, method, steady), &loaded_image.image, source) else {
        return;
    };
    let session = load_session(app_handle.clone(), method);
    CACHE.spawn(
        app_handle,
        loaded_image,
        job,
        true,
        session,
        move |session, base, progress| {
            let input = capture_sharpening::ai_input(base, &path, steady)?;
            run_denoiser(&input, session.as_ref(), progress)
        },
    );
}

pub fn has_cached_entry(path: &str, method: DenoiseMethod, steady: bool) -> bool {
    let source = source_string(path);
    CACHE.has_entry(&key(&source, method, steady), &source)
}

pub fn is_generating(path: &str) -> bool {
    let source = source_string(path);
    DenoiseMethod::ALL.iter().any(|&method| {
        [false, true]
            .into_iter()
            .any(|steady| CACHE.is_pending(&key(&source, method, steady)))
    })
}

pub fn wanted_keys(path: &str, adjustments: &serde_json::Value) -> Vec<String> {
    let steady = shake_reduction::is_enabled(adjustments);
    let method = DenoiseMethod::from_adjustments(adjustments);
    is_enabled(adjustments)
        .then(|| key(&source_string(path), method, steady))
        .into_iter()
        .collect()
}

pub fn cancel(path: &str, keys: Option<&[String]>) {
    CACHE.cancel(path, keys);
}

pub fn generate_for_base(
    app_handle: &tauri::AppHandle,
    path: &str,
    base: &DynamicImage,
    method: DenoiseMethod,
    steady: bool,
) -> Result<bool, String> {
    if let Some(waiting) = shake_reduction::wait(path, steady) {
        return waiting;
    }
    CACHE.generate_blocking(
        app_handle,
        path,
        base,
        key(&source_string(path), method, steady),
        load_session(app_handle.clone(), method),
        |session, base, progress| {
            let input = capture_sharpening::ai_input(base, path, steady)?;
            run_denoiser(&input, session.as_ref(), progress)
        },
    )
}

#[tauri::command]
pub fn clear_ai_denoise_cache() -> Result<(), String> {
    CACHE.clear()
}
