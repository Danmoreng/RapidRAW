use std::{
    collections::HashMap,
    fs,
    path::{Component, Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub(super) enum SidecarFormat {
    Compose,
    Rapidraw,
    Xmp,
}

impl SidecarFormat {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Compose => "compose",
            Self::Rapidraw => "rapidraw",
            Self::Xmp => "xmp",
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum VariantKey {
    Original,
    Compose(u32),
    Rapidraw(String),
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct SidecarFile {
    pub relative_path: String,
    pub format: SidecarFormat,
    pub variant: VariantKey,
}

pub(super) struct Photo {
    pub relative_path: String,
    pub sidecars: Vec<SidecarFile>,
}

pub(super) struct Inventory {
    pub root: PathBuf,
    pub photos: Vec<Photo>,
    pub warnings: Vec<String>,
}

#[derive(Serialize)]
pub(super) struct MigrationPlan {
    path: String,
    photos: usize,
    compose_sidecars: usize,
    rapidraw_sidecars: usize,
    xmp_sidecars: usize,
    warnings: Vec<String>,
}

impl Inventory {
    pub fn plan(&self) -> MigrationPlan {
        let mut plan = MigrationPlan {
            path: self.root.to_str().expect("validated root path").to_owned(),
            photos: self.photos.len(),
            compose_sidecars: 0,
            rapidraw_sidecars: 0,
            xmp_sidecars: 0,
            warnings: self.warnings.clone(),
        };
        for sidecar in self.photos.iter().flat_map(|photo| &photo.sidecars) {
            match sidecar.format {
                SidecarFormat::Compose => plan.compose_sidecars += 1,
                SidecarFormat::Rapidraw => plan.rapidraw_sidecars += 1,
                SidecarFormat::Xmp => plan.xmp_sidecars += 1,
            }
        }
        plan
    }
}

pub(super) fn photo_kind(path: &Path) -> Option<&'static str> {
    let extension = path.extension()?.to_str()?.to_ascii_lowercase();
    match extension.as_str() {
        "cr3" => Some("cr3"),
        "jpg" | "jpeg" => Some("jpeg"),
        "png" => Some("png"),
        _ => None,
    }
}

pub(super) fn canonical_root(path: &Path) -> Result<PathBuf> {
    let root = fs::canonicalize(path).with_context(|| format!("Could not access {:?}.", path))?;
    ensure!(root.is_dir(), "The catalogue root must be a folder.");
    ensure!(root.to_str().is_some(), "The root path is not valid UTF-8.");
    Ok(root)
}

pub(super) fn relative(root: &Path, path: &Path) -> Result<String> {
    let components = path.strip_prefix(root)?.components();
    let parts: Vec<_> = components
        .map(|item| match item {
            Component::Normal(name) => name.to_str().context("The filename is not valid UTF-8."),
            _ => anyhow::bail!("Invalid path below the catalogue root."),
        })
        .collect::<Result<_>>()?;
    ensure!(!parts.is_empty(), "A photo needs a filename.");
    Ok(parts.join("/"))
}

pub(super) fn resolve_relative(root: &Path, relative: &str) -> Result<PathBuf> {
    let mut target = root.to_path_buf();
    for name in relative.split('/') {
        let part = Path::new(name);
        let mut components = part.components();
        ensure!(
            matches!(components.next(), Some(Component::Normal(value)) if value == name)
                && components.next().is_none(),
            "The saved path component {name:?} cannot be used on this platform."
        );
        target.push(part);
    }
    Ok(target)
}

pub(super) fn scan(path: &Path) -> Result<Inventory> {
    let root = canonical_root(path)?;
    scan_entries(&root, &root, true)
}

pub(super) fn scan_folder(root: &Path, folder: &Path) -> Result<Inventory> {
    scan_entries(root, folder, false)
}

fn scan_entries(root: &Path, folder: &Path, recursive: bool) -> Result<Inventory> {
    let mut folders = vec![folder.to_path_buf()];
    let mut photos = Vec::new();
    let mut warnings = Vec::new();
    while let Some(folder) = folders.pop() {
        let entries =
            fs::read_dir(&folder).with_context(|| format!("Could not read {:?}.", folder))?;
        let mut files = Vec::new();
        for entry in entries {
            let entry = entry?;
            let kind = entry.file_type()?;
            let path = entry.path();
            if kind.is_symlink() {
                warnings.push(format!("Skipped symbolic link {:?}.", path));
            } else if entry.file_name().to_str().is_none() {
                warnings.push(format!("Skipped unsupported filename {:?}.", path));
            } else if kind.is_dir() && recursive {
                folders.push(path);
            } else if kind.is_file() {
                files.push(path);
            }
        }
        files.sort_unstable();
        let mut by_filename = HashMap::new();
        let mut by_stem = HashMap::new();
        for path in files.iter().filter(|path| photo_kind(path).is_some()) {
            let filename = path
                .file_name()
                .and_then(|name| name.to_str())
                .expect("validated filename");
            let index = photos.len();
            by_filename.insert(filename, index);
            // A stand-alone basename.xmp is associated with the CR3 if the camera JPEG is also present.
            let stem = path
                .file_stem()
                .and_then(|name| name.to_str())
                .unwrap_or(filename);
            if photo_kind(path) == Some("cr3") {
                by_stem.insert(stem, index);
            } else {
                by_stem.entry(stem).or_insert(index);
            }
            photos.push(Photo {
                relative_path: relative(root, path)?,
                sidecars: Vec::new(),
            });
        }
        for path in files.iter().filter(|path| photo_kind(path).is_none()) {
            let name = path
                .file_name()
                .and_then(|name| name.to_str())
                .expect("validated filename");
            let Some((filename, format, variant)) = sidecar_target(name) else {
                continue;
            };
            let index = by_filename.get(filename).or_else(|| {
                (format == SidecarFormat::Xmp)
                    .then(|| by_stem.get(filename))
                    .flatten()
            });
            if let Some(&index) = index {
                photos[index].sidecars.push(SidecarFile {
                    relative_path: relative(root, path)?,
                    format,
                    variant,
                });
            }
        }
    }
    photos.sort_unstable_by(|a, b| a.relative_path.cmp(&b.relative_path));
    warnings.sort_unstable();
    Ok(Inventory {
        root: root.to_path_buf(),
        photos,
        warnings,
    })
}

fn sidecar_target(name: &str) -> Option<(&str, SidecarFormat, VariantKey)> {
    if let Some(source) = name.strip_suffix(".rrcompose.json") {
        if let Some((filename, number)) = source.rsplit_once(".vc-") {
            if let Ok(copy) = number.parse::<u32>() {
                if copy > 0 && number == copy.to_string() {
                    return Some((filename, SidecarFormat::Compose, VariantKey::Compose(copy)));
                }
            }
        }
        return Some((source, SidecarFormat::Compose, VariantKey::Original));
    }
    if let Some(source) = name.strip_suffix(".rrdata") {
        if let Some((filename, id)) = source.rsplit_once('.') {
            if id.len() == 6 && id.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Some((
                    filename,
                    SidecarFormat::Rapidraw,
                    VariantKey::Rapidraw(id.to_ascii_lowercase()),
                ));
            }
        }
        return Some((source, SidecarFormat::Rapidraw, VariantKey::Original));
    }
    let (source, extension) = name.rsplit_once('.')?;
    extension.eq_ignore_ascii_case("xmp").then_some((
        source,
        SidecarFormat::Xmp,
        VariantKey::Original,
    ))
}
