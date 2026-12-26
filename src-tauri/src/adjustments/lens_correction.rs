pub use super::lens_profile::{LensCorrectionInfo, Shot};
use super::lens_profile::{LensDatabase, significant_distortion, significant_tca};
use crate::decode::raw_processing::{EmbeddedLens, embedded_lens};
use crate::library::file_ops::read_file_mapped;
use crate::library::sidecars::parse_virtual_path;
use glam::{DMat3, DVec3, Mat3, Vec3};
#[cfg(target_os = "android")]
use include_dir::{Dir, include_dir};
use rawler::decoders::Orientation;
use rawler::dng::opcodes::{FixVignetteRadial, GainMap as DngGainMap, Opcode, WarpRectilinear};
use rawler::imgop::Dim2;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
#[cfg(not(target_os = "android"))]
use std::fs;
use std::sync::{Arc, Mutex, OnceLock};
#[cfg(not(target_os = "android"))]
use tauri::Manager;
#[cfg(not(target_os = "android"))]
use walkdir::WalkDir;
#[cfg(target_os = "android")]
static LENS_DB_DIR: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/lensfun_db");

const MAX_CACHED_PROFILES: usize = 1024;
const MAX_CACHED_SHOTS: usize = 1 << 16;
const TCA_FIT_SAMPLES: usize = 64;
const GAIN_MAP_POINTS: usize = 65;

static DATABASE: OnceLock<LensDatabase> = OnceLock::new();

pub type LensProfile = super::lens_profile::LensProfile<GainMap>;
type ResolvedLens = super::lens_profile::ResolvedLens<GainMap>;

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct GainMap {
    pub size: [usize; 2],
    pub gains: Vec<[f32; 3]>,
    pub camera: [[f32; 3]; 3],
    pub camera_inverse: [[f32; 3]; 3],
}

impl GainMap {
    pub fn apply(&self, rgb: &mut [f32], u: f32, v: f32, amount: f32) {
        let gain = 1.0 + (Vec3::from(self.gain(u, v)) - 1.0) * amount;
        let camera = Mat3::from_cols_array_2d(&self.camera_inverse) * Vec3::from_slice(rgb) * gain;
        rgb[..3].copy_from_slice(&(Mat3::from_cols_array_2d(&self.camera) * camera).to_array());
    }

    fn gain(&self, u: f32, v: f32) -> [f32; 3] {
        let axis = |t: f32, n: usize| {
            let q = (t * (n - 1) as f32).clamp(0.0, (n - 1) as f32);
            let i = q.floor() as usize;
            (i, (i + 1).min(n - 1), q - i as f32)
        };
        let (x0, x1, wx) = axis(u, self.size[0]);
        let (y0, y1, wy) = axis(v, self.size[1]);
        let at = |x: usize, y: usize| self.gains[y * self.size[0] + x];
        let (a, b, c, d) = (at(x0, y0), at(x1, y0), at(x0, y1), at(x1, y1));
        std::array::from_fn(|i| {
            let top = a[i] + (b[i] - a[i]) * wx;
            let bottom = c[i] + (d[i] - c[i]) * wx;
            top + (bottom - top) * wy
        })
    }
}

type ShotKey = (String, String, String, [Option<u32>; 3]);
type ProfileKey = (ShotKey, Option<(String, String)>);

fn clean_exif_text(value: &str) -> &str {
    value.trim().trim_matches('"')
}

fn exif_number(exif: &HashMap<String, String>, key: &str) -> Option<f32> {
    let text = exif.get(key)?.trim();
    let text = text.strip_prefix("f/").unwrap_or(text);
    let end = text
        .find(|c: char| !(c.is_ascii_digit() || c == '.'))
        .unwrap_or(text.len());
    text[..end]
        .parse::<f32>()
        .ok()
        .filter(|v| v.is_finite() && *v > 0.0)
}

impl Shot {
    pub fn from_exif(exif: &HashMap<String, String>) -> Self {
        let text = |key: &str| exif.get(key).map_or("", |v| clean_exif_text(v)).to_string();
        Self {
            make: text("Make"),
            model: text("Model"),
            lens_model: text("LensModel"),
            focal: exif_number(exif, "FocalLength"),
            aperture: exif_number(exif, "FNumber")
                .or_else(|| exif_number(exif, "ApertureValue").map(|av| 2f32.powf(av / 2.0))),
            distance: exif_number(exif, "SubjectDistance"),
        }
    }

    fn read(source_path: &str) -> Self {
        let path = std::path::Path::new(source_path);
        crate::metadata::exif_processing::read_rrexif_sidecar(path)
            .or_else(|| {
                let bytes = read_file_mapped(path).ok()?;
                Some(crate::metadata::exif_processing::read_exif_data_from_bytes(
                    source_path,
                    &bytes,
                ))
            })
            .map(|exif| Self::from_exif(&exif))
            .unwrap_or_default()
    }

    fn key(&self) -> ShotKey {
        (
            self.make.clone(),
            self.model.clone(),
            self.lens_model.clone(),
            [self.focal, self.aperture, self.distance].map(|value| value.map(f32::to_bits)),
        )
    }
}

fn database() -> Option<&'static LensDatabase> {
    DATABASE.get()
}

fn profile_cache() -> &'static Mutex<HashMap<ProfileKey, Option<Arc<ResolvedLens>>>> {
    static CACHE: OnceLock<Mutex<HashMap<ProfileKey, Option<Arc<ResolvedLens>>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn shot_cache() -> &'static Mutex<HashMap<String, Arc<Shot>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, Arc<Shot>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn source_key(path: &str) -> String {
    parse_virtual_path(path).0.to_string_lossy().into_owned()
}

fn store_shot(source: String, shot: Arc<Shot>) {
    let mut cache = shot_cache().lock().unwrap();
    if cache.len() >= MAX_CACHED_SHOTS {
        cache.clear();
    }
    cache.insert(source, shot);
}

fn shot_of(source: &str) -> Arc<Shot> {
    if let Some(shot) = shot_cache().lock().unwrap().get(source) {
        return Arc::clone(shot);
    }
    let shot = Arc::new(Shot::read(source));
    store_shot(source.to_string(), Arc::clone(&shot));
    shot
}

pub fn remember_shot(path: &str, shot: Shot) {
    store_shot(source_key(path), Arc::new(shot));
}

fn lens_selection(adjustments: &Value) -> Option<Option<(String, String)>> {
    if adjustments
        .get("lensCorrectionMode")
        .and_then(Value::as_str)
        == Some("auto")
    {
        return Some(None);
    }
    let name = |key: &str| {
        adjustments
            .get(key)
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    Some(Some((name("lensMaker")?, name("lensModel")?)))
}

fn plane_tca(plane: [f64; 7], green: [f64; 7], warped: bool) -> [f64; 3] {
    let at = |p: &[f64; 7], u: f64| p.iter().rev().fold(0.0, |sum, c| sum * u + c);
    let (mut normal, mut target) = (DMat3::ZERO, DVec3::ZERO);
    for i in 0..=TCA_FIT_SAMPLES {
        let u = i as f64 / TCA_FIT_SAMPLES as f64;
        let g = at(&green, u);
        let r = if warped { u * g } else { u };
        let basis = DVec3::new(1.0, r, r * r);
        normal += DMat3::from_cols(basis * basis.x, basis * basis.y, basis * basis.z);
        target += basis * (at(&plane, u) / g);
    }
    (normal.inverse() * target).to_array()
}

fn warp_terms(warp: &WarpRectilinear) -> (Option<[f64; 7]>, Option<[f64; 6]>) {
    let planes = match warp.coeffs.as_slice() {
        [plane] => [plane; 3],
        [red, green, blue] => [red, green, blue],
        _ => return (None, None),
    };
    let [red, green, blue] = planes.map(|c| [c.k_r0, 0.0, c.k_r1, 0.0, c.k_r2, 0.0, c.k_r3]);
    let distortion = significant_distortion(green);
    let warped = distortion.is_some();
    let [r, b] = [red, blue].map(|plane| plane_tca(plane, green, warped));
    let tca = significant_tca([r[0], b[0], r[1], b[1], r[2], b[2]]);
    (distortion, tca)
}

fn map_gain(map: &DngGainMap, x: f64, y: f64) -> [f64; 3] {
    let axis = |t: f64, points: u32, spacing: f64, origin: f64| {
        let last = points as usize - 1;
        if last == 0 {
            return (0, 0, 0.0);
        }
        let index = ((t - origin) / spacing).clamp(0.0, last as f64);
        let i = (index as usize).min(last - 1);
        (i, i + 1, index - i as f64)
    };
    let (v0, v1, fv) = axis(y, map.map_points_v, map.map_spacing_v, map.map_origin_v);
    let (h0, h1, fh) = axis(x, map.map_points_h, map.map_spacing_h, map.map_origin_h);
    let planes = map.area.plane_range(3);
    let map_planes = map.map_planes as usize;
    std::array::from_fn(|c| {
        if !planes.contains(&c) {
            return 1.0;
        }
        let plane = (c - planes.start).min(map_planes - 1);
        let at = |v: usize, h: usize| {
            map.gain_map[(v * map.map_points_h as usize + h) * map_planes + plane] as f64
        };
        let top = at(v0, h0) + (at(v0, h1) - at(v0, h0)) * fh;
        let bottom = at(v1, h0) + (at(v1, h1) - at(v1, h0)) * fh;
        top + (bottom - top) * fv
    })
}

fn radial_gain(vignette: &FixVignetteRadial, (w, h): (f64, f64), x: f64, y: f64) -> f64 {
    let (cx, cy) = (vignette.c_x * w, vignette.c_y * h);
    let radius = cx.max(w - cx).hypot(cy.max(h - cy));
    let r2 = ((x - cx).powi(2) + (y - cy).powi(2)) / (radius * radius);
    let [k0, k1, k2, k3, k4] = vignette.k;
    1.0 + r2 * (k0 + r2 * (k1 + r2 * (k2 + r2 * (k3 + r2 * k4))))
}

fn embedded_gain_map(lens: &EmbeddedLens) -> Option<GainMap> {
    let (stage, crop) = (lens.stage, lens.crop);
    let maps: Vec<&DngGainMap> = lens
        .opcodes
        .iter()
        .filter_map(|op| match op {
            Opcode::GainMap(map)
                if map.area.top == 0
                    && map.area.left == 0
                    && map.area.bottom as usize >= stage.h
                    && map.area.right as usize >= stage.w
                    && map.area.row_pitch == 1
                    && map.area.col_pitch == 1 =>
            {
                Some(map)
            }
            _ => None,
        })
        .collect();
    let vignettes: Vec<&FixVignetteRadial> = lens
        .opcodes
        .iter()
        .filter_map(|op| match op {
            Opcode::FixVignetteRadial(vignette) => Some(vignette),
            _ => None,
        })
        .collect();
    if maps.is_empty() && vignettes.is_empty() {
        return None;
    }
    let full = (stage.w as f64, stage.h as f64);
    let raw = |u: f64, v: f64| match lens.orientation {
        Orientation::Normal => (u, v),
        Orientation::HorizontalFlip => (1.0 - u, v),
        Orientation::Rotate180 => (1.0 - u, 1.0 - v),
        Orientation::VerticalFlip => (u, 1.0 - v),
        Orientation::Transpose => (v, u),
        Orientation::Rotate90 => (v, 1.0 - u),
        Orientation::Transverse => (1.0 - v, 1.0 - u),
        Orientation::Rotate270 => (1.0 - v, u),
    };
    let last = (GAIN_MAP_POINTS - 1) as f64;
    let gains: Vec<[f32; 3]> = (0..GAIN_MAP_POINTS * GAIN_MAP_POINTS)
        .map(|n| {
            let (u, v) = raw(
                (n % GAIN_MAP_POINTS) as f64 / last,
                (n / GAIN_MAP_POINTS) as f64 / last,
            );
            let x = crop.p.x as f64 + u * crop.d.w as f64;
            let y = crop.p.y as f64 + v * crop.d.h as f64;
            let radial: f64 = vignettes
                .iter()
                .map(|vignette| radial_gain(vignette, full, x, y))
                .product();
            let mut gain = [radial; 3];
            for map in &maps {
                let map = map_gain(map, x / full.0, y / full.1);
                gain.iter_mut().zip(map).for_each(|(g, m)| *g *= m);
            }
            gain.map(|g| g as f32)
        })
        .collect();
    if gains.iter().flatten().all(|&g| g == 1.0) {
        return None;
    }
    let camera = Mat3::from_cols_array_2d(&lens.camera).transpose();
    Some(GainMap {
        size: [GAIN_MAP_POINTS; 2],
        gains,
        camera: camera.to_cols_array_2d(),
        camera_inverse: camera.inverse().to_cols_array_2d(),
    })
}

fn embedded_profile(lens: &EmbeddedLens) -> Option<LensProfile> {
    let (distortion, tca) = lens
        .opcodes
        .iter()
        .find_map(|op| match op {
            Opcode::WarpRectilinear(warp) => Some(warp_terms(warp)),
            _ => None,
        })
        .unwrap_or_default();
    let gain_map = embedded_gain_map(lens);
    if distortion.is_none() && tca.is_none() && gain_map.is_none() {
        return None;
    }
    let diagonal = |d: Dim2| (d.w as f64).hypot(d.h as f64);
    Some(LensProfile {
        distortion,
        tca,
        vignetting: None,
        gain_map,
        distortion_scale: diagonal(lens.crop.d) / diagonal(lens.stage),
        vignetting_scale: 1.0,
    })
}

fn embedded_cache() -> &'static Mutex<HashMap<String, Option<Arc<ResolvedLens>>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, Option<Arc<ResolvedLens>>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn embedded(source: &str) -> Option<Arc<ResolvedLens>> {
    if let Some(cached) = embedded_cache().lock().unwrap().get(source) {
        return cached.clone();
    }
    let resolved = read_file_mapped(std::path::Path::new(source))
        .ok()
        .and_then(|bytes| embedded_lens(&bytes))
        .and_then(|lens| embedded_profile(&lens))
        .map(|profile| {
            let shot = shot_of(source);
            Arc::new(ResolvedLens {
                info: LensCorrectionInfo {
                    maker: shot.make.clone(),
                    model: shot.model.clone(),
                    distortion: profile.distortion.is_some(),
                    tca: profile.tca.is_some(),
                    vignetting: profile.gain_map.is_some(),
                },
                profile,
            })
        });
    let mut cache = embedded_cache().lock().unwrap();
    if cache.len() >= MAX_CACHED_PROFILES {
        cache.clear();
    }
    cache.insert(source.to_string(), resolved.clone());
    resolved
}

fn resolve(path: &str, adjustments: &Value) -> Option<Arc<ResolvedLens>> {
    let selection = lens_selection(adjustments)?;
    let source = source_key(path);
    let auto = selection.is_none();
    lensfun(&source, selection).or_else(|| auto.then(|| embedded(&source)).flatten())
}

fn lensfun(source: &str, selection: Option<(String, String)>) -> Option<Arc<ResolvedLens>> {
    let db = database()?;
    let shot = shot_of(source);
    let key = (shot.key(), selection);
    if let Some(cached) = profile_cache().lock().unwrap().get(&key) {
        return cached.clone();
    }
    let resolved = db.resolve(&shot, &key.1).map(Arc::new);
    let mut cache = profile_cache().lock().unwrap();
    if cache.len() >= MAX_CACHED_PROFILES {
        cache.clear();
    }
    cache.insert(key, resolved.clone());
    resolved
}

pub fn has_lens_selection(adjustments: &Value) -> bool {
    lens_selection(adjustments).is_some()
}

pub const LENS_NO_ZOOM_OUT_KEY: &str = "lensNoZoomOut";

pub fn corrects_distortion(adjustments: &Value) -> bool {
    has_lens_selection(adjustments)
        && adjustments["lensDistortionEnabled"]
            .as_bool()
            .unwrap_or(true)
}

pub fn keep_lens_scale(adjustments: &mut Value) {
    if corrects_distortion(adjustments) {
        adjustments[LENS_NO_ZOOM_OUT_KEY] = Value::Bool(true);
    }
}

pub fn same_lens_selection(a: &Value, b: &Value) -> bool {
    lens_selection(a) == lens_selection(b)
}

pub fn lens_profile(path: &str, adjustments: &Value) -> Option<LensProfile> {
    resolve(path, adjustments).map(|r| r.profile.clone())
}

pub fn forget_lens_profiles(path: &str) {
    let source = source_key(path);
    shot_cache().lock().unwrap().remove(&source);
    embedded_cache().lock().unwrap().remove(&source);
}

pub fn init_lensfun_db(app_handle: &tauri::AppHandle) {
    let _ = DATABASE.set(load_lensfun_db(app_handle));
}

fn load_lensfun_db(app_handle: &tauri::AppHandle) -> LensDatabase {
    let mut combined_db = LensDatabase {
        cameras: Vec::new(),
        lenses: Vec::new(),
    };

    #[cfg(target_os = "android")]
    {
        let _ = app_handle;
        log::info!("Loading Lensfun DB from embedded assets (Android path)");

        for file in LENS_DB_DIR.files() {
            let is_xml = file
                .path()
                .extension()
                .and_then(|s| s.to_str())
                .map(|s| s.eq_ignore_ascii_case("xml"))
                .unwrap_or(false);

            if is_xml {
                if let Some(xml_content) = file.contents_utf8() {
                    match quick_xml::de::from_str::<LensDatabase>(xml_content) {
                        Ok(mut db) => {
                            combined_db.cameras.append(&mut db.cameras);
                            combined_db.lenses.append(&mut db.lenses);
                        }
                        Err(e) => {
                            log::error!("Failed to parse embedded XML {:?}: {}", file.path(), e)
                        }
                    }
                }
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let resource_path = app_handle
            .path()
            .resolve("lensfun_db", tauri::path::BaseDirectory::Resource)
            .expect("failed to resolve lensfun_db directory");

        if !resource_path.exists() {
            log::error!("Lensfun DB directory not found at: {:?}", resource_path);
            return combined_db;
        }

        for entry in WalkDir::new(resource_path)
            .into_iter()
            .filter_map(Result::ok)
            .filter(|e| e.path().extension().is_some_and(|ext| ext == "xml"))
        {
            let path = entry.path();
            log::info!("Processing file: {:?}", path);
            match fs::read_to_string(path) {
                Ok(xml_content) => match quick_xml::de::from_str::<LensDatabase>(&xml_content) {
                    Ok(mut db) => {
                        combined_db.cameras.append(&mut db.cameras);
                        combined_db.lenses.append(&mut db.lenses);
                    }
                    Err(e) => {
                        log::error!("Failed to parse Lensfun XML file {:?}: {}", path, e);
                    }
                },
                Err(e) => log::error!("Failed to read Lensfun XML file {:?}: {}", path, e),
            }
        }
    }

    log::info!(
        "Loaded {} lenses and {} cameras from Lensfun database.",
        combined_db.lenses.len(),
        combined_db.cameras.len()
    );
    combined_db
}

#[tauri::command]
pub fn get_lensfun_makers() -> Result<Vec<String>, String> {
    let db = database().ok_or("Lens database not loaded")?;
    let mut makers: Vec<String> = db.lenses.iter().map(|lens| lens.get_maker()).collect();
    makers.sort_unstable();
    makers.dedup();
    Ok(makers)
}

#[tauri::command]
pub fn get_lensfun_lenses_for_maker(maker: String) -> Result<Vec<String>, String> {
    let db = database().ok_or("Lens database not loaded")?;
    let maker_lenses = db.lenses_for_maker(&maker);
    let mut models: Vec<String> = maker_lenses
        .iter()
        .map(|lens| lens.get_display_name(&maker_lenses))
        .collect();
    models.sort_unstable();
    models.dedup();
    Ok(models)
}

#[tauri::command]
pub fn get_lens_correction_info(path: String, selection: Value) -> Option<LensCorrectionInfo> {
    let reference = crate::video::timelapse::frame_path(&parse_virtual_path(&path).0, None);
    resolve(reference.as_deref().unwrap_or(&path), &selection).map(|r| r.info.clone())
}
