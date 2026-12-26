use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::Read,
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

use anyhow::{Context, Result, ensure};
use serde_json::Value;

use crate::sidecar::{
    ColorLabel, Flag, Sidecar, catalogue_recipe_version, clean_tags, from_compose, from_legacy,
};
use crate::xmp_fields::{extract_xmp_label, extract_xmp_rating, extract_xmp_tags};

use super::exif::PhotoExif;
use super::inventory::{SidecarFile, SidecarFormat, VariantKey, photo_kind, resolve_relative};

const MAX_RECIPE_BYTES: u64 = 32 * 1024 * 1024;

pub(super) struct FileIdentity {
    pub bytes: i64,
    pub modified_ns: Option<i64>,
    pub fingerprint: [u8; 32],
}

pub(super) struct ImportedPhoto {
    pub relative_path: String,
    pub filename: String,
    pub parent: String,
    pub kind: &'static str,
    pub identity: FileIdentity,
    pub exif: PhotoExif,
    pub variants: Vec<ImportedVariant>,
}

pub(super) struct ImportedVariant {
    pub copy_number: u32,
    pub legacy_key: Option<String>,
    pub was_saved: bool,
    pub recipe: Sidecar,
    pub error: Option<String>,
    pub sources: Vec<ArchivedSidecar>,
    pub tags: Vec<ImportedTag>,
}

pub(super) struct ArchivedSidecar {
    pub relative_path: String,
    pub format: SidecarFormat,
    pub fingerprint: [u8; 32],
    pub payload: Vec<u8>,
    pub selected_recipe: bool,
}

pub(super) struct ImportedTag {
    pub label: String,
    pub provenance: &'static str,
    pub accepted: bool,
}

fn checked_file(root: &Path, relative: &str) -> Result<PathBuf> {
    let source = resolve_relative(root, relative)?;
    let metadata =
        fs::symlink_metadata(&source).with_context(|| format!("Could not find {relative:?}."))?;
    ensure!(
        metadata.is_file(),
        "Expected a regular file at {relative:?}."
    );
    let canonical = fs::canonicalize(&source)?;
    ensure!(
        canonical.starts_with(root),
        "The file {relative:?} leads outside the catalogue root."
    );
    Ok(canonical)
}

pub(super) fn stamp(root: &Path, relative: &str) -> Result<(i64, Option<i64>)> {
    let path = checked_file(root, relative)?;
    let metadata = fs::metadata(path)?;
    let modified = metadata
        .modified()?
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|time| i64::try_from(time.as_nanos()).ok());
    Ok((i64::try_from(metadata.len())?, modified))
}

pub(super) fn identify(root: &Path, relative: &str) -> Result<FileIdentity> {
    let path = checked_file(root, relative)?;
    identify_file(&path)
}

pub(super) fn read_exif(root: &Path, relative: &str) -> Result<PhotoExif> {
    Ok(PhotoExif::read(&checked_file(root, relative)?))
}

pub(super) fn identify_file(path: &Path) -> Result<FileIdentity> {
    let mut file = File::open(path)?;
    let before = file.metadata()?;
    let mut hasher = blake3::Hasher::new();
    hasher.update_reader(&mut file)?;
    let after = file.metadata()?;
    ensure!(
        before.len() == after.len() && before.modified()? == after.modified()?,
        "The photo {path:?} changed during scanning."
    );
    let modified_ns = after
        .modified()?
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|time| i64::try_from(time.as_nanos()).ok());
    Ok(FileIdentity {
        bytes: i64::try_from(after.len())?,
        modified_ns,
        fingerprint: *hasher.finalize().as_bytes(),
    })
}

pub(super) fn archive(root: &Path, sidecar: SidecarFile) -> Result<ArchivedSidecar> {
    let path = checked_file(root, &sidecar.relative_path)?;
    let mut file = File::open(path)?;
    let before = file.metadata()?;
    let mut payload = Vec::new();
    (&mut file)
        .take(MAX_RECIPE_BYTES + 1)
        .read_to_end(&mut payload)?;
    ensure!(
        payload.len() as u64 <= MAX_RECIPE_BYTES,
        "The sidecar {:?} is too large.",
        sidecar.relative_path
    );
    let after = file.metadata()?;
    ensure!(
        before.len() == after.len() && before.modified()? == after.modified()?,
        "The sidecar {:?} changed during reading.",
        sidecar.relative_path
    );
    let fingerprint = *blake3::hash(&payload).as_bytes();
    Ok(ArchivedSidecar {
        relative_path: sidecar.relative_path,
        format: sidecar.format,
        fingerprint,
        payload,
        selected_recipe: false,
    })
}

pub(super) fn read(
    root: &Path,
    relative_path: String,
    sidecars: Vec<SidecarFile>,
) -> Result<ImportedPhoto> {
    let kind = photo_kind(Path::new(&relative_path)).context("Unsupported photo type.")?;
    let identity = identify(root, &relative_path)?;
    let exif = read_exif(root, &relative_path)?;
    ensure!(
        stamp(root, &relative_path)? == (identity.bytes, identity.modified_ns),
        "The photo {relative_path:?} changed during scanning."
    );
    let mut by_compose = BTreeMap::from([(0, Vec::new())]);
    let mut by_legacy = BTreeMap::new();
    for sidecar in sidecars {
        let source = archive(root, sidecar.clone())?;
        match sidecar.variant {
            VariantKey::Original => by_compose.entry(0).or_default().push(source),
            VariantKey::Compose(copy) => by_compose.entry(copy).or_default().push(source),
            VariantKey::Rapidraw(key) => by_legacy.entry(key).or_insert_with(Vec::new).push(source),
        }
    }
    let mut next_copy = by_compose.last_key_value().map_or(0, |(last, _)| *last);
    let mut variants: Vec<_> = by_compose
        .into_iter()
        .map(|(copy, sources)| import_variant(copy, None, sources, kind == "cr3"))
        .collect();
    for (key, sources) in by_legacy {
        next_copy = next_copy
            .checked_add(1)
            .context("Too many virtual copies.")?;
        variants.push(import_variant(next_copy, Some(key), sources, kind == "cr3"));
    }
    let (parent, filename) = relative_path
        .rsplit_once('/')
        .unwrap_or(("", &relative_path));
    Ok(ImportedPhoto {
        parent: parent.to_owned(),
        filename: filename.to_owned(),
        relative_path,
        kind,
        identity,
        exif,
        variants,
    })
}

fn import_variant(
    copy_number: u32,
    legacy_key: Option<String>,
    mut sources: Vec<ArchivedSidecar>,
    raw: bool,
) -> ImportedVariant {
    // Compose supplies all fields when present. The upstream recipe takes precedence over XMP.
    let selected = sources
        .iter()
        .position(|doc| doc.format == SidecarFormat::Compose)
        .or_else(|| {
            sources
                .iter()
                .position(|doc| doc.format == SidecarFormat::Rapidraw)
        });
    let mut tags = Vec::new();
    let mut error = None;
    let mut recipe = Sidecar::default();
    if let Some(index) = selected {
        let source = &mut sources[index];
        source.selected_recipe = true;
        let parsed = match source.format {
            SidecarFormat::Compose => from_compose(&source.payload),
            SidecarFormat::Rapidraw => from_legacy(&source.payload, raw),
            SidecarFormat::Xmp => unreachable!("XMP does not describe a develop recipe"),
        };
        match parsed {
            Ok(parsed) => {
                tags.extend(
                    parsed
                        .organization
                        .tags
                        .iter()
                        .cloned()
                        .map(|label| ImportedTag {
                            label,
                            provenance: "manual",
                            accepted: true,
                        }),
                );
                recipe = parsed;
            }
            Err(failure) => error = Some(failure.to_string()),
        }
    }
    let compose_owns_metadata =
        selected.is_some_and(|index| sources[index].format == SidecarFormat::Compose);
    for source in &sources {
        if source.format == SidecarFormat::Rapidraw {
            let legacy_tags = read_legacy_tags(&source.payload);
            let accepted = !compose_owns_metadata;
            tags.extend(
                legacy_tags
                    .into_iter()
                    .map(|(label, provenance)| ImportedTag {
                        label,
                        provenance,
                        accepted,
                    }),
            );
        } else if source.format == SidecarFormat::Xmp {
            if let Ok(xmp) = std::str::from_utf8(&source.payload) {
                if !compose_owns_metadata && error.is_none() {
                    fill_xmp_metadata(&mut recipe, xmp);
                }
                let decoded = extract_xmp_tags(xmp)
                    .into_iter()
                    .filter_map(decode_xml)
                    .collect::<Vec<_>>();
                tags.extend(
                    clean_tags(decoded.iter().map(String::as_str))
                        .into_iter()
                        .map(|label| ImportedTag {
                            label,
                            provenance: "xmp",
                            accepted: !compose_owns_metadata,
                        }),
                );
            }
        }
    }
    recipe.organization.tags = clean_tags(
        tags.iter()
            .filter(|tag| tag.accepted)
            .map(|tag| tag.label.as_str()),
    );
    recipe.version = catalogue_recipe_version(recipe.edit, &recipe.masks);
    ImportedVariant {
        copy_number,
        legacy_key,
        was_saved: selected.is_some(),
        recipe,
        error,
        sources,
        tags,
    }
}

fn decode_xml(value: String) -> Option<String> {
    quick_xml::escape::unescape(&value)
        .ok()
        .map(|text| text.into_owned())
}

fn fill_xmp_metadata(recipe: &mut Sidecar, content: &str) {
    if let Some(rating) = extract_xmp_rating(content) {
        if rating == -1 && recipe.flag.is_none() {
            recipe.flag = Some(Flag::Reject);
        } else if recipe.rating == 0 && (0..=5).contains(&rating) {
            recipe.rating = rating as u8;
        }
    }
    if recipe.organization.color_label.is_none() {
        recipe.organization.color_label =
            extract_xmp_label(content)
                .and_then(decode_xml)
                .and_then(|label| {
                    serde_json::from_value(Value::String(label.trim().to_ascii_lowercase())).ok()
                });
    }
}

fn read_legacy_tags(payload: &[u8]) -> Vec<(String, &'static str)> {
    let mut tags = Vec::new();
    if let Ok(data) = serde_json::from_slice::<Value>(payload) {
        for tag in data["tags"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
        {
            let (label, provenance) = if let Some(manual) = tag.strip_prefix("user:") {
                (manual, "manual")
            } else if tag.starts_with("color:") {
                continue;
            } else {
                (tag, "legacy_unknown")
            };
            tags.extend(
                clean_tags([label])
                    .into_iter()
                    .map(|label| (label, provenance)),
            );
        }
    }
    tags
}

pub(super) fn color_code(color: Option<ColorLabel>) -> i32 {
    color.map_or(0, |label| label as i32)
}
