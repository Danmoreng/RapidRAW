use std::collections::HashSet;
use std::ffi::{CString, c_char, c_int};
use std::fs;
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::ptr;

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::color_edits::{curves_default, mixer_default};
use crate::healing::HealingStroke;
use crate::masks::{self, LocalMask, LocalWork};
use crate::raw::{ffi_result, ffi_string};
use crate::recipe::{Edit, RawProfile};

#[derive(Clone, Deserialize, Serialize)]
pub(crate) struct Sidecar {
    pub version: u32,
    pub edit: Edit,
    pub rating: u8,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub flag: Option<Flag>,
    #[serde(flatten)]
    pub organization: Organization,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub healing: Vec<HealingStroke>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub masks: Vec<LocalMask>,
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Flag {
    Pick,
    Reject,
}

impl Flag {
    pub fn code(flag: Option<Self>) -> c_int {
        match flag {
            None => 0,
            Some(Self::Pick) => 1,
            Some(Self::Reject) => 2,
        }
    }
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
#[repr(i32)]
pub(crate) enum ColorLabel {
    Red = 1,
    Yellow = 2,
    Green = 3,
    Blue = 4,
    Purple = 5,
}

impl ColorLabel {
    pub fn from_code(code: c_int) -> Result<Option<Self>> {
        Ok(match code {
            0 => None,
            1 => Some(Self::Red),
            2 => Some(Self::Yellow),
            3 => Some(Self::Green),
            4 => Some(Self::Blue),
            5 => Some(Self::Purple),
            _ => anyhow::bail!("Invalid photo color label."),
        })
    }
}

#[derive(Clone, Default, Deserialize, Serialize)]
pub(crate) struct Organization {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color_label: Option<ColorLabel>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
}

impl Organization {
    fn is_empty(&self) -> bool {
        self.color_label.is_none() && self.tags.is_empty()
    }
}

pub(crate) fn clean_tags<'a>(tags: impl IntoIterator<Item = &'a str>) -> Vec<String> {
    let mut seen = HashSet::new();
    tags.into_iter()
        .map(str::trim)
        .filter(|tag| !tag.is_empty() && !tag.contains(['\0', '\n', '\r']))
        .filter(|tag| seen.insert(tag.to_lowercase()))
        .map(str::to_owned)
        .collect()
}

pub(crate) const MAX_RECIPE_BYTES: u64 = 32 * 1024 * 1024;
const BASE_VERSION: u32 = 1;
const PROFILE_VERSION: u32 = 2;
const LENS_VERSION: u32 = 3;
const COLOR_VERSION: u32 = 4;
const FLAG_VERSION: u32 = 5;
const CROP_ASPECT_VERSION: u32 = 6;
const GLOBAL_VERSION: u32 = 7;
const DETAIL_VERSION: u32 = 8;
const ORGANIZATION_VERSION: u32 = 9;
const PERSPECTIVE_VERSION: u32 = 10;
const HEALING_VERSION: u32 = 11;
const GRADING_VERSION: u32 = 12;
const MONOCHROME_VERSION: u32 = 13;
const LUT_VERSION: u32 = 14;
const MASK_VERSION: u32 = 15;
const EXTENDED_MASK_VERSION: u32 = 16;
const RANGE_MASK_VERSION: u32 = 17;
const CHROMATIC_ABERRATION_VERSION: u32 = 18;
const DEFRINGE_VERSION: u32 = 19;
const BM3D_VERSION: u32 = 20;
const PHOTO_AI_VERSION: u32 = 21;
const LENS_ADJUSTMENT_VERSION: u32 = 23;
const CAMERA_MATCH_VERSION: u32 = 24;
const PHOTO_BRUSH_VERSION: u32 = 25;

pub(crate) fn catalogue_recipe_version(edit: Edit, masks: &[LocalMask], healing: &[HealingStroke]) -> u32 {
    if healing.iter().any(HealingStroke::copies_photo) {
        PHOTO_BRUSH_VERSION
    } else if edit.matches_camera() {
        CAMERA_MATCH_VERSION
    } else if edit.has_lens_adjustments() {
        LENS_ADJUSTMENT_VERSION
    } else if edit.bm3d.method == crate::denoise::DenoiseMethod::Nind || masks.iter().any(LocalMask::uses_sky_mask) {
        PHOTO_AI_VERSION
    } else if !edit.bm3d.is_off() {
        BM3D_VERSION
    } else if edit.has_defringe() {
        DEFRINGE_VERSION
    } else if edit.has_manual_ca() {
        CHROMATIC_ABERRATION_VERSION
    } else if masks.iter().any(LocalMask::uses_range_mask) {
        RANGE_MASK_VERSION
    } else if masks.iter().any(LocalMask::uses_extended_mask) {
        EXTENDED_MASK_VERSION
    } else if masks.is_empty() {
        LUT_VERSION
    } else {
        MASK_VERSION
    }
}

impl Default for Sidecar {
    fn default() -> Self {
        Self {
            version: BASE_VERSION,
            edit: Edit::default(),
            rating: 0,
            flag: None,
            organization: Organization::default(),
            healing: Vec::new(),
            masks: Vec::new(),
        }
    }
}

fn sibling(source: &Path, suffix: &str) -> PathBuf {
    let mut path = source.as_os_str().to_owned();
    path.push(suffix);
    path.into()
}

fn read_optional(path: &Path) -> Result<Option<Vec<u8>>> {
    match fs::read(path) {
        Ok(bytes) => Ok(Some(bytes)),
        Err(error) if error.kind() == ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error).context("Could not read sidecar."),
    }
}

pub(crate) fn from_compose(bytes: &[u8]) -> Result<Sidecar> {
    let mut sidecar: Sidecar =
        serde_json::from_slice(bytes).context("Compose sidecar is damaged.")?;
    ensure!(
        (BASE_VERSION..=PHOTO_BRUSH_VERSION).contains(&sidecar.version)
            && (sidecar.version >= PHOTO_BRUSH_VERSION || !sidecar.healing.iter().any(HealingStroke::copies_photo))
            && (sidecar.version >= CAMERA_MATCH_VERSION || !sidecar.edit.matches_camera())
            && (sidecar.version >= LENS_ADJUSTMENT_VERSION || !sidecar.edit.has_lens_adjustments())
            && (sidecar.version >= PHOTO_AI_VERSION || (sidecar.edit.bm3d.method != crate::denoise::DenoiseMethod::Nind
                && !sidecar.masks.iter().any(LocalMask::uses_sky_mask)))
            && (sidecar.version >= BM3D_VERSION || sidecar.edit.bm3d.is_off())
            && (sidecar.version >= DEFRINGE_VERSION || !sidecar.edit.has_defringe())
            && (sidecar.version >= CHROMATIC_ABERRATION_VERSION || !sidecar.edit.has_manual_ca())
            && (sidecar.version >= RANGE_MASK_VERSION || !sidecar.masks.iter().any(LocalMask::uses_range_mask))
            && (sidecar.version >= EXTENDED_MASK_VERSION || !sidecar.masks.iter().any(LocalMask::uses_extended_mask))
            && (sidecar.version >= MASK_VERSION || sidecar.masks.is_empty())
            && (sidecar.version >= LUT_VERSION || sidecar.edit.lut.is_default())
            && (sidecar.version >= MONOCHROME_VERSION || sidecar.edit.monochrome.is_default())
            && (sidecar.version >= GRADING_VERSION || sidecar.edit.color_grading.is_default())
            && (sidecar.version >= HEALING_VERSION || sidecar.healing.is_empty())
            && (sidecar.version >= PERSPECTIVE_VERSION || sidecar.edit.perspective.is_empty())
            && (sidecar.version >= ORGANIZATION_VERSION || sidecar.organization.is_empty())
            && (sidecar.version >= DETAIL_VERSION || !sidecar.edit.has_detail_settings())
            && (sidecar.version >= GLOBAL_VERSION || sidecar.edit.global_values() == [0.0; 6])
            && (sidecar.version >= CROP_ASPECT_VERSION || sidecar.edit.crop_aspect == 0.0)
            && (sidecar.version >= FLAG_VERSION || sidecar.flag.is_none())
            && (sidecar.version >= PROFILE_VERSION || sidecar.edit.raw_profile.is_none())
            && (sidecar.version >= LENS_VERSION || sidecar.edit.lens_corrections == 0)
            && (sidecar.version >= COLOR_VERSION
                || (curves_default(&sidecar.edit.curves)
                    && mixer_default(&sidecar.edit.color_mixer))),
        "Unsupported Compose sidecar version."
    );
    sidecar.edit = Edit::from_values(sidecar.edit.values())?;
    sidecar.rating = sidecar.rating.min(5);
    for stroke in &sidecar.healing {
        stroke.validate()?;
    }
    masks::validate(&sidecar.masks)?;
    sidecar.organization.tags = clean_tags(sidecar.organization.tags.iter().map(String::as_str));
    Ok(sidecar)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn older_lens_flags_keep_lensfun_and_other_edits() -> Result<()> {
        let mut recipe = Sidecar::default();
        recipe.version = 22;
        recipe.edit.lens_corrections = Edit::LEGACY_LENS_FLAGS;
        recipe.edit.exposure = 0.5;
        recipe.rating = 3;
        let loaded = from_compose(&serde_json::to_vec(&recipe)?)?;
        assert_eq!(loaded.edit.lens_corrections, crate::lens::ALL);
        assert_eq!(loaded.edit.exposure, 0.5);
        assert_eq!(loaded.rating, 3);

        recipe.version = LENS_ADJUSTMENT_VERSION;
        recipe.edit.lens_vignetting_adjustment = -40.0;
        let loaded = from_compose(&serde_json::to_vec(&recipe)?)?;
        assert_eq!(loaded.edit.lens_corrections, crate::lens::ALL);
        assert_eq!(loaded.edit.lens_vignetting_adjustment, -40.0);
        Ok(())
    }
}

fn legacy(path: &Path) -> Result<Option<Sidecar>> {
    read_optional(&sibling(path, ".rrdata"))?
        .as_deref()
        .map(|bytes| from_legacy(bytes, crate::export_metadata::is_cr3(path)))
        .transpose()
}

pub(crate) fn from_legacy(bytes: &[u8], raw: bool) -> Result<Sidecar> {
    let data: Value = serde_json::from_slice(bytes).context("RapidRAW sidecar is damaged.")?;
    let floats = &data["adjustments"];
    let number = |name: &str| floats[name].as_f64().unwrap_or_default() as f32;
    let matched = raw && floats["cameraMatch"] == true;
    // RapidRAW's exposure UI uses 0.8 input units per EV. Geometry and other
    // adjustments stay in the legacy file until their processing is shared.
    let edit = Edit {
        exposure: number("exposure") / 0.8,
        raw_profile: matched.then_some(RawProfile::MatchCamera),
        agx: matched && floats["toneMapper"] == "agx",
        temperature: number("temperature"),
        tint: number("tint"),
        ..Edit::default()
    };
    let tags = data["tags"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str);
    let color_label = tags
        .clone()
        .filter_map(|tag| tag.strip_prefix("color:"))
        .find_map(|name| ColorLabel::deserialize(Value::String(name.to_owned())).ok());
    Ok(Sidecar {
        version: if matched { CAMERA_MATCH_VERSION } else { BASE_VERSION },
        edit: Edit::from_values(edit.values())?,
        rating: data["rating"].as_u64().unwrap_or(0).min(5) as u8,
        flag: match data["flag"].as_str() {
            Some("pick") => Some(Flag::Pick),
            Some("reject") => Some(Flag::Reject),
            _ => None,
        },
        organization: Organization {
            color_label,
            tags: clean_tags(tags.filter_map(|tag| tag.strip_prefix("user:"))),
        },
        healing: Vec::new(),
        masks: Vec::new(),
    })
}

fn compose_sidecar(source: &Path, copy: u32) -> PathBuf {
    if copy == 0 {
        sibling(source, ".rrcompose.json")
    } else {
        sibling(source, &format!(".vc-{copy}.rrcompose.json"))
    }
}

fn load(source: &Path, copy: u32) -> Result<(Sidecar, bool)> {
    if let Some(bytes) = read_optional(&compose_sidecar(source, copy))? {
        return Ok((from_compose(&bytes)?, true));
    }
    ensure!(copy == 0, "The virtual copy sidecar is missing.");
    if let Some(sidecar) = legacy(source)? {
        return Ok((sidecar, true));
    }
    Ok((Sidecar::default(), false))
}

fn save(
    source: &Path,
    copy: u32,
    create: bool,
    mut edit: Edit,
    edit_length: usize,
    rating: u8,
    flag: Option<Flag>,
    organization: Option<Organization>,
    work: Option<(LocalWork, bool)>,
) -> Result<()> {
    let destination = compose_sidecar(source, copy);
    let existing = if create {
        None
    } else {
        if let Some(bytes) = read_optional(&destination)? {
            Some(from_compose(&bytes)?)
        } else {
            ensure!(copy == 0, "The virtual copy sidecar is missing.");
            if organization.is_none() {
                legacy(source).ok().flatten()
            } else {
                None
            }
        }
    };
    if let Some(sidecar) = existing.as_ref() {
        if edit_length < Edit::MONOCHROME_OFFSET {
            edit.color_grading = sidecar.edit.color_grading;
        }
        if edit_length < Edit::LUT_OFFSET {
            edit.monochrome = sidecar.edit.monochrome;
        }
        if edit_length < Edit::CHROMATIC_ABERRATION_OFFSET {
            edit.lut = sidecar.edit.lut;
        }
        if edit_length < Edit::DEFRINGE_OFFSET {
            edit.chromatic_aberration_red_cyan = sidecar.edit.chromatic_aberration_red_cyan;
            edit.chromatic_aberration_blue_yellow = sidecar.edit.chromatic_aberration_blue_yellow;
        }
        if edit_length < Edit::BM3D_OFFSET {
            edit.defringe_purple = sidecar.edit.defringe_purple;
            edit.defringe_green = sidecar.edit.defringe_green;
        }
        if edit_length < Edit::LENS_ADJUSTMENT_OFFSET {
            edit.bm3d = sidecar.edit.bm3d;
        }
        if edit_length < Edit::LENGTH {
            edit.lens_distortion_adjustment = sidecar.edit.lens_distortion_adjustment;
            edit.lens_vignetting_adjustment = sidecar.edit.lens_vignetting_adjustment;
        }
    }
    let (base_organization, base_work) = existing
        .map(|sidecar| (sidecar.organization, LocalWork { healing: sidecar.healing, masks: sidecar.masks }))
        .unwrap_or_default();
    let organization = organization.unwrap_or(base_organization);
    let LocalWork { healing, masks } = match work {
        Some((work, true)) => work,
        Some((work, false)) => LocalWork { healing: work.healing, masks: base_work.masks },
        None => base_work,
    };
    let sidecar = Sidecar {
        version: if healing.iter().any(HealingStroke::copies_photo) || edit.matches_camera() || edit.has_lens_adjustments() || !edit.bm3d.is_off()
            || edit.has_defringe() || edit.has_manual_ca() || !masks.is_empty() {
            catalogue_recipe_version(edit, &masks, &healing)
        } else if !edit.lut.is_default() {
            LUT_VERSION
        } else if !edit.monochrome.is_default() {
            MONOCHROME_VERSION
        } else if !edit.color_grading.is_default() {
            GRADING_VERSION
        } else if !healing.is_empty() {
            HEALING_VERSION
        } else if !edit.perspective.is_empty() {
            PERSPECTIVE_VERSION
        } else if !organization.is_empty() {
            ORGANIZATION_VERSION
        } else if edit.has_detail_settings() {
            DETAIL_VERSION
        } else if edit.global_values() != [0.0; 6] {
            GLOBAL_VERSION
        } else if edit.crop_aspect != 0.0 {
            CROP_ASPECT_VERSION
        } else if flag.is_some() {
            FLAG_VERSION
        } else if !curves_default(&edit.curves) || !mixer_default(&edit.color_mixer) {
            COLOR_VERSION
        } else if edit.lens_corrections != 0 {
            LENS_VERSION
        } else if edit.raw_profile.is_some() {
            PROFILE_VERSION
        } else {
            BASE_VERSION
        },
        edit,
        rating,
        flag,
        organization,
        healing,
        masks,
    };
    write_json(&destination, &sidecar, !create)
        .map_err(|error| anyhow::anyhow!("Could not save the Compose sidecar. {error}"))
}

pub(crate) fn write_json(
    destination: &Path,
    value: &impl Serialize,
    overwrite: bool,
) -> Result<()> {
    let parent = destination
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    serde_json::to_writer_pretty(file.as_file_mut(), value)?;
    file.write_all(b"\n")?;
    ensure!(
        file.as_file().metadata()?.len() <= MAX_RECIPE_BYTES,
        "This recipe exceeds 32 MiB. Remove a copied area or a mask before saving."
    );
    file.as_file().sync_all()?;
    if overwrite {
        file.persist(destination)?;
    } else {
        file.persist_noclobber(destination)?;
    }
    #[cfg(unix)]
    fs::File::open(parent)?.sync_all()?;
    Ok(())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_v3(
    source: *const c_char,
    edit: *mut f32,
    edit_length: usize,
    metadata: *mut [c_int; 2],
) -> c_int {
    unsafe { sidecar_load_for_photo(source, 0, edit, edit_length, metadata) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_for_photo(
    source: *const c_char,
    copy: u32,
    edit: *mut f32,
    edit_length: usize,
    metadata: *mut [c_int; 2],
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length) && !metadata.is_null(),
            "Invalid sidecar output."
        );
        let (sidecar, _) = load(Path::new(unsafe { ffi_string(source)? }), copy)?;
        unsafe {
            sidecar.edit.write_wire(edit, edit_length);
            *metadata = [i32::from(sidecar.rating), Flag::code(sidecar.flag)];
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_for_photo_v2(
    source: *const c_char,
    copy: u32,
    edit: *mut f32,
    edit_length: usize,
    metadata: *mut [c_int; 3],
    tags: *mut *mut c_char,
) -> c_int {
    unsafe {
        sidecar_load_for_photo_v3(
            source,
            copy,
            edit,
            edit_length,
            metadata,
            tags,
            ptr::null_mut(),
        )
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_for_photo_v3(
    source: *const c_char,
    copy: u32,
    edit: *mut f32,
    edit_length: usize,
    metadata: *mut [c_int; 3],
    tags: *mut *mut c_char,
    healing: *mut *mut c_char,
) -> c_int {
    unsafe {
        sidecar_load_for_photo_v4(source, copy, edit, edit_length, metadata, tags, healing, ptr::null_mut())
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_for_photo_v4(
    source: *const c_char,
    copy: u32,
    edit: *mut f32,
    edit_length: usize,
    metadata: *mut [c_int; 3],
    tags: *mut *mut c_char,
    healing: *mut *mut c_char,
    has_saved_recipe: *mut c_int,
) -> c_int {
    unsafe { load_wire(source, copy, edit, edit_length, metadata, tags, healing, has_saved_recipe, false) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_load_for_photo_v5(
    source: *const c_char, copy: u32, edit: *mut f32, edit_length: usize, metadata: *mut [c_int; 3],
    tags: *mut *mut c_char, work: *mut *mut c_char, has_saved_recipe: *mut c_int,
) -> c_int {
    unsafe { load_wire(source, copy, edit, edit_length, metadata, tags, work, has_saved_recipe, true) }
}

unsafe fn load_wire(
    source: *const c_char, copy: u32, edit: *mut f32, edit_length: usize, metadata: *mut [c_int; 3],
    tags: *mut *mut c_char, healing: *mut *mut c_char, has_saved_recipe: *mut c_int, full_work: bool,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null()
                && Edit::accepts_length(edit_length)
                && !metadata.is_null()
                && !tags.is_null(),
            "Invalid sidecar output."
        );
        let (sidecar, saved) = load(Path::new(unsafe { ffi_string(source)? }), copy)?;
        let tag_string = (!sidecar.organization.tags.is_empty())
            .then(|| CString::new(sidecar.organization.tags.join("\n")))
            .transpose()?;
        let healing_string = if !healing.is_null() && full_work {
            Some(CString::new(serde_json::to_string(&LocalWork {
                healing: sidecar.healing, masks: sidecar.masks,
            })?)?)
        } else if !healing.is_null() && !sidecar.healing.is_empty() {
            Some(CString::new(serde_json::to_string(&sidecar.healing)?)?)
        } else {
            None
        };
        unsafe {
            sidecar.edit.write_wire(edit, edit_length);
            *metadata = [
                i32::from(sidecar.rating),
                Flag::code(sidecar.flag),
                sidecar
                    .organization
                    .color_label
                    .map_or(0, |label| label as c_int),
            ];
            *tags = tag_string.map_or(ptr::null_mut(), CString::into_raw);
            if !healing.is_null() {
                *healing = healing_string.map_or(ptr::null_mut(), CString::into_raw);
            }
            if !has_saved_recipe.is_null() {
                *has_saved_recipe = c_int::from(saved);
            }
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_free_tags(tags: *mut c_char) {
    if !tags.is_null() {
        drop(unsafe { CString::from_raw(tags) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_free_healing(healing: *mut c_char) {
    unsafe { sidecar_free_tags(healing) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_save_v3(
    source: *const c_char,
    edit: *const f32,
    edit_length: usize,
    rating: c_int,
    flag: c_int,
) -> c_int {
    unsafe { sidecar_save_for_photo(source, 0, 0, edit, edit_length, rating, flag) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_save_for_photo(
    source: *const c_char,
    copy: u32,
    create: c_int,
    edit: *const f32,
    edit_length: usize,
    rating: c_int,
    flag: c_int,
) -> c_int {
    ffi_result(1, || {
        unsafe {
            save_wire(
                source,
                copy,
                create,
                edit,
                edit_length,
                rating,
                flag,
                None,
                None,
            )
        }?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_save_for_photo_v2(
    source: *const c_char,
    copy: u32,
    create: c_int,
    edit: *const f32,
    edit_length: usize,
    rating: c_int,
    flag: c_int,
    color_label: c_int,
    tags: *const c_char,
) -> c_int {
    unsafe {
        sidecar_save_for_photo_v3(
            source,
            copy,
            create,
            edit,
            edit_length,
            rating,
            flag,
            color_label,
            tags,
            ptr::null(),
        )
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_save_for_photo_v3(
    source: *const c_char,
    copy: u32,
    create: c_int,
    edit: *const f32,
    edit_length: usize,
    rating: c_int,
    flag: c_int,
    color_label: c_int,
    tags: *const c_char,
    healing: *const c_char,
) -> c_int {
    ffi_result(1, || {
        let organization = Organization {
            color_label: ColorLabel::from_code(color_label)?,
            tags: clean_tags(unsafe { ffi_string(tags)? }.lines()),
        };
        let work = if healing.is_null() {
            None
        } else {
            let json = unsafe { ffi_string(healing)? };
            let replace_masks = !json.trim_start().starts_with('[');
            Some((masks::parse_work(json)?, replace_masks))
        };
        unsafe {
            save_wire(
                source,
                copy,
                create,
                edit,
                edit_length,
                rating,
                flag,
                Some(organization),
                work,
            )
        }?;
        Ok(0)
    })
}

unsafe fn save_wire(
    source: *const c_char,
    copy: u32,
    create: c_int,
    edit: *const f32,
    edit_length: usize,
    rating: c_int,
    flag: c_int,
    organization: Option<Organization>,
    work: Option<(LocalWork, bool)>,
) -> Result<()> {
    ensure!(
        !edit.is_null()
            && Edit::accepts_length(edit_length)
            && (0..=5).contains(&rating)
            && matches!(create, 0 | 1)
            && (create == 0 || copy > 0),
        "Invalid sidecar edit."
    );
    let flag = match flag {
        0 => None,
        1 => Some(Flag::Pick),
        2 => Some(Flag::Reject),
        _ => anyhow::bail!("Invalid photo flag."),
    };
    save(
        Path::new(unsafe { ffi_string(source)? }),
        copy,
        create != 0,
        unsafe { Edit::read_wire(edit, edit_length) }?,
        edit_length,
        rating as u8,
        flag,
        organization,
        work,
    )
}
