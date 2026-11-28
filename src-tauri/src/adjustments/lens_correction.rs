pub use super::lens_profile::{LensCorrectionInfo, LensProfile, Shot};
use super::lens_profile::{LensDatabase, ResolvedLens};
use crate::library::file_ops::read_file_mapped;
use crate::library::sidecars::parse_virtual_path;
#[cfg(target_os = "android")]
use include_dir::{Dir, include_dir};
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

static DATABASE: OnceLock<LensDatabase> = OnceLock::new();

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

fn resolve(path: &str, adjustments: &Value) -> Option<Arc<ResolvedLens>> {
    let selection = lens_selection(adjustments)?;
    let db = database()?;
    let shot = shot_of(&source_key(path));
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

pub fn same_lens_selection(a: &Value, b: &Value) -> bool {
    lens_selection(a) == lens_selection(b)
}

pub fn lens_profile(path: &str, adjustments: &Value) -> Option<LensProfile> {
    resolve(path, adjustments).map(|r| r.profile.clone())
}

pub fn forget_lens_profiles(path: &str) {
    shot_cache().lock().unwrap().remove(&source_key(path));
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
