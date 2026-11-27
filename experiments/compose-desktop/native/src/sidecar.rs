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
}

const BASE_VERSION: u32 = 1;
const PROFILE_VERSION: u32 = 2;
const LENS_VERSION: u32 = 3;
const COLOR_VERSION: u32 = 4;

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
        (BASE_VERSION..=COLOR_VERSION).contains(&sidecar.version)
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

fn legacy(path: &Path) -> Result<(Edit, u8)> {
    let Some(bytes) = read_optional(&sibling(path, ".rrdata"))? else {
        return Ok((Edit::default(), 0));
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
    ))
}

pub(crate) fn load(source: &Path) -> Result<(Edit, u8)> {
    match read_optional(&sibling(source, ".rrcompose.json"))? {
        Some(bytes) => {
            let sidecar = from_compose(&bytes)?;
            Ok((sidecar.edit, sidecar.rating))
        }
        None => legacy(source),
    }
}

fn save(source: &Path, edit: Edit, rating: u8) -> Result<()> {
    let destination = sibling(source, ".rrcompose.json");
    if let Some(bytes) = read_optional(&destination)? {
        from_compose(&bytes)?;
    }
    let sidecar = Sidecar {
        version: if !curves_default(&edit.curves) || !mixer_default(&edit.color_mixer) {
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
    };
    write_json(&destination, &sidecar, true).context("Could not save the Compose sidecar.")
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
unsafe extern "C" fn sidecar_load_v2(
    source: *const c_char,
    edit: *mut [f32; Edit::LENGTH],
    edit_length: usize,
    rating: *mut c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && edit_length == Edit::LENGTH && !rating.is_null(),
            "Invalid sidecar output."
        );
        let (recipe, stars) = load(Path::new(unsafe { ffi_string(source)? }))?;
        unsafe {
            *edit = recipe.values();
            *rating = i32::from(stars);
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn sidecar_save_v2(
    source: *const c_char,
    edit: *const [f32; Edit::LENGTH],
    edit_length: usize,
    rating: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && edit_length == Edit::LENGTH && (0..=5).contains(&rating),
            "Invalid sidecar edit."
        );
        save(
            Path::new(unsafe { ffi_string(source)? }),
            Edit::from_values(unsafe { *edit })?,
            rating as u8,
        )?;
        Ok(0)
    })
}
