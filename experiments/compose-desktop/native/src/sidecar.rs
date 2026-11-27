use std::ffi::{c_char, c_int};
use std::fs::{self, File};
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::color_edits::{curves_default, mixer_default};
use crate::raw::{ffi_result, ffi_string};
use crate::recipe::Edit;

#[derive(Deserialize, Serialize)]
struct Sidecar {
    version: u32,
    edit: Edit,
    rating: u8,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    flag: Option<Flag>,
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Flag {
    Pick,
    Reject,
}

const BASE_VERSION: u32 = 1;
const PROFILE_VERSION: u32 = 2;
const LENS_VERSION: u32 = 3;
const COLOR_VERSION: u32 = 4;
const FLAG_VERSION: u32 = 5;
const CROP_ASPECT_VERSION: u32 = 6;
const GLOBAL_VERSION: u32 = 7;
const DETAIL_VERSION: u32 = 8;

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

fn from_compose(bytes: &[u8]) -> Result<Sidecar> {
    let mut sidecar: Sidecar =
        serde_json::from_slice(bytes).context("Compose sidecar is damaged.")?;
    ensure!(
        (BASE_VERSION..=DETAIL_VERSION).contains(&sidecar.version)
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
    Ok(sidecar)
}

fn legacy(path: &Path) -> Result<(Edit, u8, Option<Flag>)> {
    let Some(bytes) = read_optional(&sibling(path, ".rrdata"))? else {
        return Ok((Edit::default(), 0, None));
    };
    let data: Value = serde_json::from_slice(&bytes).context("RapidRAW sidecar is damaged.")?;
    let floats = &data["adjustments"];
    let number = |name: &str| floats[name].as_f64().unwrap_or_default() as f32;
    // RapidRAW's exposure UI uses 0.8 input units per EV. Geometry and other
    // adjustments stay in the legacy file until their processing is shared.
    let edit = Edit {
        exposure: number("exposure") / 0.8,
        temperature: number("temperature"),
        tint: number("tint"),
        ..Edit::default()
    };
    Ok((
        Edit::from_values(edit.values())?,
        data["rating"].as_u64().unwrap_or(0).min(5) as u8,
        match data["flag"].as_str() {
            Some("pick") => Some(Flag::Pick),
            Some("reject") => Some(Flag::Reject),
            _ => None,
        },
    ))
}

fn compose_sidecar(source: &Path, copy: u32) -> PathBuf {
    if copy == 0 {
        sibling(source, ".rrcompose.json")
    } else {
        sibling(source, &format!(".vc-{copy}.rrcompose.json"))
    }
}

fn load(source: &Path, copy: u32) -> Result<(Edit, u8, Option<Flag>)> {
    match read_optional(&compose_sidecar(source, copy))? {
        Some(bytes) => {
            let sidecar = from_compose(&bytes)?;
            Ok((sidecar.edit, sidecar.rating, sidecar.flag))
        }
        None if copy == 0 => legacy(source),
        None => anyhow::bail!("The virtual copy sidecar is missing."),
    }
}

fn save(source: &Path, copy: u32, create: bool, edit: Edit, rating: u8, flag: Option<Flag>) -> Result<()> {
    let destination = compose_sidecar(source, copy);
    if !create {
        if let Some(bytes) = read_optional(&destination)? {
            from_compose(&bytes)?;
        } else {
            ensure!(copy == 0, "The virtual copy sidecar is missing.");
        }
    }
    let sidecar = Sidecar {
        version: if edit.has_detail_settings() {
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
    };
    write_json(&destination, &sidecar, !create).context("Could not save the Compose sidecar.")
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
    file.as_file().sync_all()?;
    if overwrite {
        file.persist(destination)?;
    } else {
        file.persist_noclobber(destination)?;
    }
    File::open(parent)?.sync_all()?;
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
        let (recipe, stars, flag) = load(Path::new(unsafe { ffi_string(source)? }), copy)?;
        unsafe {
            recipe.write_wire(edit, edit_length);
            *metadata = [
                i32::from(stars),
                match flag {
                    Some(Flag::Pick) => 1,
                    Some(Flag::Reject) => 2,
                    None => 0,
                },
            ];
        }
        Ok(0)
    })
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
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length) && (0..=5).contains(&rating)
                && matches!(create, 0 | 1) && (create == 0 || copy > 0),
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
            rating as u8,
            flag,
        )?;
        Ok(0)
    })
}
