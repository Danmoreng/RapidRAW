use std::{
    ffi::{c_char, c_int},
    path::Path,
    ptr,
};

use anyhow::Result;
use serde::Deserialize;

use crate::{
    raw::{ffi_result, ffi_string},
    semantic::assets::{FileSpec, verify_file},
};

#[derive(Deserialize)]
struct Manifest {
    files: Vec<FileSpec>,
}

pub(crate) const SKY: &str = include_str!("sky-model.json");
pub(crate) const NIND: &str = include_str!("nind-model.json");
pub(crate) const FACES: &str = include_str!("faces-model.json");
pub(crate) const PEOPLE: &str = include_str!("people-model.json");

pub(crate) fn verify(directory: &Path, manifest: &str) -> Result<()> {
    let directory = directory.canonicalize()?;
    for file in &serde_json::from_str::<Manifest>(manifest)?.files {
        verify_file(&directory, file)?;
    }
    Ok(())
}

#[unsafe(no_mangle)]
extern "C" fn photo_model_manifest(model: c_int) -> *const c_char {
    match model {
        0 => concat!(include_str!("sky-model.json"), "\0")
            .as_ptr()
            .cast(),
        1 => concat!(include_str!("nind-model.json"), "\0")
            .as_ptr()
            .cast(),
        2 => concat!(include_str!("faces-model.json"), "\0")
            .as_ptr()
            .cast(),
        3 => concat!(include_str!("people-model.json"), "\0")
            .as_ptr()
            .cast(),
        _ => ptr::null(),
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn photo_model_verify(model: c_int, directory: *const c_char) -> c_int {
    ffi_result(1, || {
        let manifest = match model {
            0 => SKY,
            1 => NIND,
            2 => FACES,
            3 => PEOPLE,
            _ => anyhow::bail!("Unknown photo model."),
        };
        verify(Path::new(unsafe { ffi_string(directory)? }), manifest)?;
        Ok(0)
    })
}
