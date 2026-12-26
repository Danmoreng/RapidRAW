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
const TOOL_VERSION: u32 = 10;
const NIND_VERSION: u32 = 11;
const LENS_ADJUSTMENT_VERSION: u32 = 12;
const CAMERA_MATCH_VERSION: u32 = 13;
const GROUPS: u8 = 0b1_1111;
// Stable groups of AdjustmentTool bits from EditTransfer.kt.
const TOOLS_BY_GROUP: [u32; 5] = [0x3, 0x1fc, 0x1e00, 0x6000, 0x38000];

fn valid_tools(groups: u8, tools: u32) -> bool {
    let allowed = TOOLS_BY_GROUP.iter().enumerate().fold(0, |allowed, (index, mask)| {
        if groups & (1 << index) != 0 { allowed | mask } else { allowed }
    });
    tools != 0 && tools & !allowed == 0 &&
        TOOLS_BY_GROUP.iter().enumerate().all(|(index, mask)| {
            groups & (1 << index) == 0 || tools & mask != 0
        })
}

#[derive(Deserialize, Serialize)]
struct Preset {
    version: u32,
    groups: u8,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    tools: Option<u32>,
    edit: Edit,
}

fn save(path: &Path, edit: Edit, groups: u8, tools: Option<u32>) -> Result<()> {
    let result = write_json(
        path,
        &Preset {
            version: if edit.matches_camera() {
                CAMERA_MATCH_VERSION
            } else if edit.has_lens_adjustments() {
                LENS_ADJUSTMENT_VERSION
            } else if edit.bm3d.method == crate::denoise::DenoiseMethod::Nind {
                NIND_VERSION
            } else if tools.is_some() {
                TOOL_VERSION
            } else if !edit.bm3d.is_off() {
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
            tools,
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
    unsafe { read_preset(path, edit, edit_length, groups, false) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preset_load_v2(
    path: *const c_char,
    edit: *mut f32,
    edit_length: usize,
    scope: *mut [c_int; 2],
) -> c_int {
    unsafe { read_preset(path, edit, edit_length, scope.cast(), true) }
}

unsafe fn read_preset(
    path: *const c_char,
    edit: *mut f32,
    edit_length: usize,
    scope: *mut c_int,
    supports_tools: bool,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length) && !scope.is_null(),
            "Invalid preset output."
        );
        let bytes =
            fs::read(Path::new(unsafe { ffi_string(path)? })).context("Could not read preset.")?;
        let preset: Preset = serde_json::from_slice(&bytes).context("Preset is damaged.")?;
        let newest = if supports_tools || (edit_length == Edit::LENGTH
            && preset.version >= LENS_ADJUSTMENT_VERSION && preset.tools.is_none()) {
            CAMERA_MATCH_VERSION
        } else {
            BM3D_VERSION
        };
        let scope_valid = match preset.tools {
            Some(tools) => preset.version >= TOOL_VERSION && valid_tools(preset.groups, tools),
            None => preset.version != TOOL_VERSION,
        };
        ensure!(
            (VERSION..=newest).contains(&preset.version)
                && (preset.version >= CAMERA_MATCH_VERSION || !preset.edit.matches_camera())
                && (preset.version >= LENS_ADJUSTMENT_VERSION || !preset.edit.has_lens_adjustments())
                && (preset.version >= NIND_VERSION || preset.edit.bm3d.method != crate::denoise::DenoiseMethod::Nind)
                && (preset.version >= BM3D_VERSION || preset.edit.bm3d.is_off())
                && (preset.version >= DEFRINGE_VERSION || !preset.edit.has_defringe())
                && (preset.version >= CHROMATIC_ABERRATION_VERSION || !preset.edit.has_manual_ca())
                && (preset.version >= LUT_VERSION || preset.edit.lut.is_default())
                && (preset.version >= MONOCHROME_VERSION || preset.edit.monochrome.is_default())
                && (preset.version >= GRADING_VERSION || preset.edit.color_grading.is_default())
                && (preset.version >= PERSPECTIVE_VERSION || preset.edit.perspective.is_empty())
                && (preset.version >= DETAIL_VERSION || !preset.edit.has_detail_settings())
                && (1..=GROUPS).contains(&preset.groups)
                && scope_valid,
            "Unsupported preset version or adjustment scope."
        );
        let validated = Edit::from_values(preset.edit.values())?;
        unsafe {
            validated.write_wire(edit, edit_length);
            *scope = c_int::from(preset.groups);
            if supports_tools {
                *scope.add(1) = preset.tools.unwrap_or(0) as c_int;
            }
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
    unsafe { preset_save_v2(path, edit, edit_length, groups, 0) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preset_save_v2(
    path: *const c_char,
    edit: *const f32,
    edit_length: usize,
    groups: c_int,
    tools: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null()
                && Edit::accepts_length(edit_length)
                && (1..=c_int::from(GROUPS)).contains(&groups)
                && (tools == 0 || valid_tools(groups as u8, tools as u32)),
            "Invalid preset edit or adjustment scope."
        );
        let tools = (tools != 0).then_some(tools as u32);
        let path = Path::new(unsafe { ffi_string(path)? });
        save(path, unsafe { Edit::read_wire(edit, edit_length) }?, groups as u8, tools)?;
        Ok(0)
    })
}
