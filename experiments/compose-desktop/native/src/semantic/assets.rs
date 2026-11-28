use std::{
    fs::File,
    io::{self, Read},
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use serde::Deserialize;
use sha2::{Digest, Sha256};

pub(super) const MANIFEST: &str = include_str!("embeddinggemma2-fp32.json");

#[derive(Deserialize)]
pub(crate) struct FileSpec {
    pub path: String,
    bytes: u64,
    sha256: String,
}

#[derive(Deserialize)]
struct Graph {
    path: String,
    weights: String,
}

#[derive(Deserialize)]
struct Graphs {
    text: Graph,
    vision: Graph,
}

#[derive(Deserialize)]
struct Manifest {
    files: Vec<FileSpec>,
    graphs: Graphs,
}

pub(super) struct ModelAssets {
    pub tokenizer: PathBuf,
    pub text: PathBuf,
    pub vision: PathBuf,
}

pub(super) fn verify(directory: &Path) -> Result<ModelAssets> {
    let directory = directory
        .canonicalize()
        .context("The model directory is unavailable.")?;
    let manifest: Manifest = serde_json::from_str(MANIFEST)?;
    for file in &manifest.files {
        verify_file(&directory, file)?;
    }
    for graph in [&manifest.graphs.text, &manifest.graphs.vision] {
        ensure!(
            [&graph.path, &graph.weights]
                .iter()
                .all(|path| manifest.files.iter().any(|file| &file.path == *path)),
            "An ONNX graph or its external weights are missing from the manifest."
        );
    }
    Ok(ModelAssets {
        tokenizer: directory.join("tokenizer.json"),
        text: directory.join(manifest.graphs.text.path),
        vision: directory.join(manifest.graphs.vision.path),
    })
}

pub(crate) fn verify_file(directory: &Path, file: &FileSpec) -> Result<PathBuf> {
    let path = directory.join(&file.path);
    let actual = path
        .canonicalize()
        .with_context(|| format!("Missing model file {}.", file.path))?;
    ensure!(
        actual.starts_with(&directory),
        "Model file {} is outside the model directory.",
        file.path
    );
    let asset = File::open(&actual).with_context(|| format!("Could not open {}.", file.path))?;
    let metadata = asset.metadata()?;
    ensure!(
        metadata.is_file() && metadata.len() == file.bytes,
        "Wrong size for model file {}.",
        file.path
    );
    let mut sha = Sha256::new();
    let copied = io::copy(&mut asset.take(file.bytes + 1), &mut sha)?;
    ensure!(
        copied == file.bytes && format!("{:x}", sha.finalize()) == file.sha256,
        "Checksum failed for model file {}.",
        file.path
    );
    Ok(actual)
}
