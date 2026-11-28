use crate::ai::base_cache::{BaseCache, CachedBase, entry_key, source_string};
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
use post::{BilinearTap, box_filter, restore_source};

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

pub fn full_strength(path: &str, method: DenoiseMethod) -> Option<Arc<CachedBase>> {
    let source = source_string(path);
    CACHE.load(&entry_key(&source, method.tag()), &source)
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
) -> Cow<'a, DynamicImage> {
    if !is_enabled(adjustments) {
        return Cow::Borrowed(base);
    }

    let strength = blend_strength(adjustments);
    if strength.0 <= 0.0 {
        return Cow::Borrowed(base);
    }

    let method = DenoiseMethod::from_adjustments(adjustments);
    let Some(entry) = full_strength(path, method) else {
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

const GRID_PERIOD: usize = 16;
const GRID_LATTICE: usize = 4;
const GRID_PHASES: usize = GRID_LATTICE * GRID_LATTICE;
const GRID_TAPS: usize = 7;
const GRID_CLIP: f32 = 1e-3;
const NYQUIST_STEP: usize = 4;
const NYQUIST_FULL: f32 = 1e-3;
const NYQUIST_NONE: f32 = 2e-3;

fn median_across_blocks(src: &[f32], dst: &mut [f32], count: usize, stride: usize) {
    const NETWORK: [(usize, usize); 16] = [
        (0, 6),
        (2, 3),
        (4, 5),
        (0, 2),
        (1, 4),
        (3, 6),
        (0, 1),
        (2, 5),
        (3, 4),
        (1, 2),
        (4, 6),
        (2, 3),
        (4, 5),
        (1, 2),
        (3, 4),
        (5, 6),
    ];
    let reach = (GRID_TAPS / 2) as isize;
    dst.par_chunks_exact_mut(GRID_PHASES)
        .enumerate()
        .for_each(|(block, out)| {
            let line = block / stride % count;
            let first = block - line * stride;
            let mut taps: [[f32; GRID_PHASES]; GRID_TAPS] = std::array::from_fn(|t| {
                let at = (line as isize + t as isize - reach).clamp(0, count as isize - 1) as usize;
                let b = first + at * stride;
                src[b * GRID_PHASES..(b + 1) * GRID_PHASES]
                    .try_into()
                    .expect("block holds every phase")
            });
            for (a, b) in NETWORK {
                let (lo, hi) = (taps[a], taps[b]);
                for p in 0..GRID_PHASES {
                    taps[a][p] = lo[p].min(hi[p]);
                    taps[b][p] = lo[p].max(hi[p]);
                }
            }
            out.copy_from_slice(&taps[GRID_TAPS / 2]);
        });
}

fn nyquist_signs(x: usize, y: usize) -> [f32; 3] {
    let sign = |n: usize| if n.is_multiple_of(2) { 1.0 } else { -1.0 };
    [sign(x + y), sign(y), sign(x)]
}

fn remove_nyquist_patterns(image: &mut Rgb32FImage, c: usize, detail: &mut [f32]) {
    const SPLINE: [f32; 10] = [1.0, 3.0, 6.0, 10.0, 12.0, 12.0, 10.0, 6.0, 3.0, 1.0];
    let w = image.width() as usize;
    let h = image.height() as usize;
    let (sw, sh) = (w.div_ceil(NYQUIST_STEP), h.div_ceil(NYQUIST_STEP));
    let reach = SPLINE.len() / 2 - NYQUIST_STEP / 2;
    let taps = |center: usize, len: usize| {
        let start = center * NYQUIST_STEP;
        SPLINE
            .iter()
            .enumerate()
            .map(move |(t, &k)| ((start + t).saturating_sub(reach).min(len - 1), k / 64.0))
    };

    let mut rows = vec![[0.0f32; 3]; h * sw];
    rows.par_chunks_exact_mut(sw)
        .enumerate()
        .for_each(|(y, out)| {
            let line = &detail[y * w..(y + 1) * w];
            for (sx, acc) in out.iter_mut().enumerate() {
                for (x, k) in taps(sx, w) {
                    let v = line[x] * k;
                    for (a, s) in acc.iter_mut().zip(nyquist_signs(x, y)) {
                        *a += v * s;
                    }
                }
            }
        });

    let mut amplitude = [
        vec![0.0f32; sw * sh],
        vec![0.0f32; sw * sh],
        vec![0.0f32; sw * sh],
    ];
    let [checker, across, along] = &mut amplitude;
    checker
        .par_chunks_exact_mut(sw)
        .zip(across.par_chunks_exact_mut(sw))
        .zip(along.par_chunks_exact_mut(sw))
        .enumerate()
        .for_each(|(sy, ((p0, p1), p2))| {
            for (y, k) in taps(sy, h) {
                for (sx, acc) in rows[y * sw..(y + 1) * sw].iter().enumerate() {
                    p0[sx] += acc[0] * k;
                    p1[sx] += acc[1] * k;
                    p2[sx] += acc[2] * k;
                }
            }
        });
    drop(rows);
    for plane in &mut amplitude {
        box_filter(plane, sw, sh, 1, 1, 1);
    }

    let (fw, fh) = ((sw * NYQUIST_STEP) as f32, (sh * NYQUIST_STEP) as f32);
    image
        .par_chunks_exact_mut(w * 3)
        .zip(detail.par_chunks_exact_mut(w))
        .enumerate()
        .for_each(|(y, (row, det))| {
            let v = (y as f32 + 0.5) / fh;
            for (x, px) in row.as_chunks_mut::<3>().0.iter_mut().enumerate() {
                let tap = BilinearTap::new((x as f32 + 0.5) / fw, v, sw, sh);
                let mut pattern = 0.0;
                for (plane, s) in amplitude.iter().zip(nyquist_signs(x, y)) {
                    let a = tap.sample(plane);
                    let keep =
                        ((NYQUIST_NONE - a.abs()) / (NYQUIST_NONE - NYQUIST_FULL)).clamp(0.0, 1.0);
                    pattern += a * keep * s;
                }
                px[c] -= pattern;
                det[x] -= pattern;
            }
        });
}

fn remove_tile_grid(image: &mut Rgb32FImage) {
    let (w, h) = (image.width() as usize, image.height() as usize);
    let (bw, bh) = (w.div_ceil(GRID_PERIOD), h.div_ceil(GRID_PERIOD));
    if bw < 2 || bh < 2 {
        return;
    }

    for c in 0..3 {
        let mut detail: Vec<f32> = image.as_raw().par_chunks_exact(3).map(|px| px[c]).collect();
        let mut low = detail.clone();
        box_filter(&mut low, w, h, 1, GRID_PERIOD / 2, GRID_PERIOD / 2 - 1);
        detail
            .par_iter_mut()
            .zip(low.par_iter())
            .for_each(|(d, &l)| *d -= l);
        drop(low);

        remove_nyquist_patterns(image, c, &mut detail);

        let mut blocks = vec![0.0f32; bw * bh * GRID_PHASES];
        let share = (GRID_PHASES as f32) / (GRID_PERIOD * GRID_PERIOD) as f32;
        blocks
            .par_chunks_exact_mut(bw * GRID_PHASES)
            .enumerate()
            .for_each(|(by, row)| {
                for py in 0..GRID_PERIOD {
                    let y = (by * GRID_PERIOD + py).min(h - 1);
                    let lane_y = py % GRID_LATTICE * GRID_LATTICE;
                    for bx in 0..bw {
                        for px in 0..GRID_PERIOD {
                            let i = y * w + (bx * GRID_PERIOD + px).min(w - 1);
                            row[bx * GRID_PHASES + lane_y + px % GRID_LATTICE] +=
                                detail[i].clamp(-GRID_CLIP, GRID_CLIP) * share;
                        }
                    }
                }
            });
        drop(detail);

        let mut across = vec![0.0f32; blocks.len()];
        median_across_blocks(&blocks, &mut across, bw, 1);
        median_across_blocks(&across, &mut blocks, bh, bw);
        drop(across);

        blocks
            .par_chunks_exact_mut(GRID_PHASES)
            .for_each(|pattern| {
                let mean = pattern.iter().sum::<f32>() / GRID_PHASES as f32;
                pattern.iter_mut().for_each(|v| *v -= mean);
            });

        image
            .par_chunks_exact_mut(w * 3)
            .enumerate()
            .for_each(|(y, row)| {
                let (by, lane_y) = (y / GRID_PERIOD, y % GRID_LATTICE * GRID_LATTICE);
                for (x, px) in row.as_chunks_mut::<3>().0.iter_mut().enumerate() {
                    let block = by * bw + x / GRID_PERIOD;
                    let v = blocks[block * GRID_PHASES + lane_y + x % GRID_LATTICE];
                    px[c] = (px[c] - v).clamp(0.0, 1.0);
                }
            });
    }
}

fn run_denoiser(
    base: &DynamicImage,
    session: Option<&Session>,
    on_progress: &(dyn Fn(f32) + Sync),
) -> Result<Rgb32FImage, String> {
    let source = base.to_rgb32f();
    let mut output = match session {
        Some(session) => {
            let mut output = crate::ai::tiling::run_ai_denoise(&source, session, on_progress)
                .map_err(|e| e.to_string())?
                .into_rgb32f();
            remove_tile_grid(&mut output);
            output
        }
        None => crate::ai::bm3d::denoise(&source, BM3D_INTENSITY, on_progress),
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

    let source = source_string(&loaded_image.path);
    let method = DenoiseMethod::from_adjustments(adjustments);
    let Some(job) = CACHE.job(
        entry_key(&source, method.tag()),
        &loaded_image.image,
        source,
    ) else {
        return;
    };
    let session = load_session(app_handle.clone(), method);
    CACHE.spawn(
        app_handle,
        loaded_image,
        job,
        true,
        session,
        |session, base, progress| run_denoiser(base, session.as_ref(), progress),
    );
}

pub fn has_cached_entry(path: &str, method: DenoiseMethod) -> bool {
    let source = source_string(path);
    CACHE.has_entry(&entry_key(&source, method.tag()), &source)
}

pub fn is_generating(path: &str) -> bool {
    let source = source_string(path);
    DenoiseMethod::ALL
        .iter()
        .any(|&method| CACHE.is_pending(&entry_key(&source, method.tag())))
}

pub fn generate_for_base(
    app_handle: &tauri::AppHandle,
    path: &str,
    base: &DynamicImage,
    method: DenoiseMethod,
) -> Result<bool, String> {
    let key = entry_key(&source_string(path), method.tag());
    CACHE.generate_blocking(
        app_handle,
        path,
        base,
        key,
        load_session(app_handle.clone(), method),
        |session, base, progress| run_denoiser(base, session.as_ref(), progress),
    )
}

#[tauri::command]
pub fn clear_ai_denoise_cache() -> Result<(), String> {
    CACHE.clear()
}
