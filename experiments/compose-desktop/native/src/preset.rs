use std::ffi::{c_char, c_int};
use std::fs;
use std::io::ErrorKind;
use std::path::Path;

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

use crate::raw::{ffi_result, ffi_string};
use crate::recipe::Edit;
use crate::sidecar::write_json;

const VERSION: u32 = 1;
const DETAIL_VERSION: u32 = 2;
const PERSPECTIVE_VERSION: u32 = 3;
const GRADING_VERSION: u32 = 4;
const MONOCHROME_VERSION: u32 = 5;
const LUT_VERSION: u32 = 6;
const CHROMATIC_ABERRATION_VERSION: u32 = 7;
const DEFRINGE_VERSION: u32 = 8;
const BM3D_VERSION: u32 = 9;
const GROUPS: u8 = 0b1_1111;

#[derive(Deserialize, Serialize)]
struct Preset {
    version: u32,
    groups: u8,
    edit: Edit,
}

fn save(path: &Path, edit: Edit, groups: u8) -> Result<()> {
    let result = write_json(
        path,
        &Preset {
            version: if !edit.bm3d.is_off() {
                BM3D_VERSION
            } else if edit.has_defringe() {
                DEFRINGE_VERSION
            } else if edit.has_manual_ca() {
                CHROMATIC_ABERRATION_VERSION
            } else if !edit.lut.is_default() {
                LUT_VERSION
            } else if !edit.monochrome.is_default() {
                MONOCHROME_VERSION
            } else if !edit.color_grading.is_default() {
                GRADING_VERSION
            } else if !edit.perspective.is_empty() {
                PERSPECTIVE_VERSION
            } else if edit.has_detail_settings() {
                DETAIL_VERSION
            } else {
                VERSION
            },
            groups,
            edit,
        },
        false,
    );
    if let Err(error) = &result
        && error
            .downcast_ref::<tempfile::PersistError>()
            .is_some_and(|failure| failure.error.kind() == ErrorKind::AlreadyExists)
    {
        anyhow::bail!("A preset with this name already exists.");
    }
    result.context("Could not save preset.")
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preset_load(
    path: *const c_char,
    edit: *mut f32,
    edit_length: usize,
    groups: *mut c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length) && !groups.is_null(),
            "Invalid preset output."
        );
        let bytes =
            fs::read(Path::new(unsafe { ffi_string(path)? })).context("Could not read preset.")?;
        let preset: Preset = serde_json::from_slice(&bytes).context("Preset is damaged.")?;
        ensure!(
            (VERSION..=BM3D_VERSION).contains(&preset.version)
                && (preset.version >= BM3D_VERSION || preset.edit.bm3d.is_off())
                && (preset.version >= DEFRINGE_VERSION || !preset.edit.has_defringe())
                && (preset.version >= CHROMATIC_ABERRATION_VERSION || !preset.edit.has_manual_ca())
                && (preset.version >= LUT_VERSION || preset.edit.lut.is_default())
                && (preset.version >= MONOCHROME_VERSION || preset.edit.monochrome.is_default())
                && (preset.version >= GRADING_VERSION || preset.edit.color_grading.is_default())
                && (preset.version >= PERSPECTIVE_VERSION || preset.edit.perspective.is_empty())
                && (preset.version >= DETAIL_VERSION || !preset.edit.has_detail_settings())
                && (1..=GROUPS).contains(&preset.groups),
            "Unsupported preset version or adjustment groups."
        );
        let validated = Edit::from_values(preset.edit.values())?;
        unsafe {
            validated.write_wire(edit, edit_length);
            *groups = c_int::from(preset.groups);
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preset_save(
    path: *const c_char,
    edit: *const f32,
    edit_length: usize,
    groups: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null()
                && Edit::accepts_length(edit_length)
                && (1..=c_int::from(GROUPS)).contains(&groups),
            "Invalid preset edit or adjustment groups."
        );
        let path = Path::new(unsafe { ffi_string(path)? });
        save(path, unsafe { Edit::read_wire(edit, edit_length) }?, groups as u8)?;
        Ok(0)
    })
}
