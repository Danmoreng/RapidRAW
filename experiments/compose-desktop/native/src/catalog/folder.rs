use std::{
    collections::{HashMap, HashSet},
    path::Path,
};

use anyhow::{Result, ensure};
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};

use crate::sidecar::from_compose;

use super::{
    Catalog, PLATFORM,
    conflicts::SidecarConflicts,
    exif::{ExifFilter, PhotoExif, store_matching},
    imported_photo::{self, ImportedPhoto},
    inventory::{self, resolve_relative},
    migration::store_photo,
    recipes::{RecipeData, RecipeVersion, require_binding},
};

const MAX_PAGE: u32 = 128;

#[derive(Default, Deserialize)]
#[serde(default)]
pub(super) struct FolderFilter {
    minimum_rating: u8,
    flag: Option<i32>,
    color_label: Option<i32>,
    query: String,
    #[serde(flatten)]
    exif: ExifFilter,
}

#[derive(Serialize)]
pub(super) struct FolderPage {
    root: String,
    items: Vec<FolderEntry>,
    next_offset: Option<u32>,
}

#[derive(Serialize)]
struct FolderEntry {
    asset: i64,
    filename: String,
    kind: String,
    available: bool,
    copy: u32,
    version: RecipeVersion,
    saved: bool,
    recipe: Option<RecipeData>,
    error: Option<String>,
    exif: PhotoExif,
}

#[derive(Serialize)]
pub(super) struct FolderReconciliation {
    root: String,
    added: usize,
    renamed: usize,
    unavailable: i64,
    warnings: Vec<String>,
    sidecar_conflicts: SidecarConflicts,
}

struct KnownAsset {
    id: i64,
    path: String,
    len: i64,
    modified_ns: Option<i64>,
    fingerprint: Vec<u8>,
    has_exif: bool,
}

impl Catalog {
    pub(super) fn list_folder(
        &self,
        path: &Path,
        offset: u32,
        limit: u32,
        filter: FolderFilter,
    ) -> Result<Option<FolderPage>> {
        ensure!(
            (1..=MAX_PAGE).contains(&limit),
            "Invalid catalogue page size."
        );
        ensure!(
            filter.minimum_rating <= 5
                && filter.flag.is_none_or(|value| (0..=2).contains(&value))
                && filter
                    .color_label
                    .is_none_or(|value| (0..=5).contains(&value)),
            "Invalid catalogue filters."
        );
        filter.exif.validate()?;
        let Some(location) = self.locate(path)? else {
            return Ok(None);
        };
        if !location.is_ready() {
            return Ok(None);
        }
        let mut conn = self.connection()?;
        let tx = conn.transaction()?;
        require_binding(&tx, &location, &self.installation)?;
        let mut statement = tx.prepare(
            "SELECT a.id, a.filename, a.kind, COALESCE(o.available, a.available), v.copy_number, v.id, v.revision,
                    v.saved_recipe, v.recipe_json, v.render_error, e.capture_date, e.camera, e.lens,
                    e.aperture, e.exposure_time, e.iso, e.focal_length
             FROM asset a JOIN variant v ON v.asset_id = a.id
             JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
             LEFT JOIN asset_exif e ON e.asset_id = a.id
             LEFT JOIN asset_observation o
               ON o.asset_id = a.id AND o.installation = ?9 AND o.platform = ?10
             WHERE a.root_id = ?1 AND a.parent_path = ?2 AND v.deleted_at IS NULL AND v.rating >= ?3
               AND (?4 IS NULL OR v.flag = ?4) AND (?5 IS NULL OR v.color_label = ?5)
               AND (?11 IS NULL OR substr(e.capture_date,1,length(?11)) = ?11)
               AND (?12 IS NULL OR e.camera = ?12) AND (?13 IS NULL OR e.lens = ?13)
               AND (?14 IS NULL OR e.aperture = ?14) AND (?15 IS NULL OR e.exposure_time = ?15)
               AND (?16 IS NULL OR e.iso = ?16) AND (?17 IS NULL OR e.focal_length = ?17)
               AND (?6 = '' OR instr(a.filename_folded, ?6) > 0
                           OR instr(e.capture_date, ?6) > 0
                           OR instr(lower(e.camera), ?6) > 0 OR instr(lower(e.lens), ?6) > 0 OR EXISTS (
                 SELECT 1 FROM assigned_tag t WHERE t.variant_id = v.id
                       AND t.accepted = 1 AND instr(t.canonical, ?6) > 0
               ))
             ORDER BY a.filename_folded, a.filename, v.copy_number, v.id LIMIT ?7 OFFSET ?8",
        )?;
        let rows = statement.query_map(
            params![
                location.root,
                location.relative,
                filter.minimum_rating,
                filter.flag,
                filter.color_label,
                filter.query.trim().to_lowercase(),
                limit + 1,
                offset,
                self.installation,
                PLATFORM,
                filter.exif.capture_date,
                filter.exif.camera,
                filter.exif.lens,
                filter.exif.aperture,
                filter.exif.exposure_time,
                filter.exif.iso,
                filter.exif.focal_length,
            ],
            |row| {
                Ok((
                    FolderEntry {
                        asset: row.get(0)?,
                        filename: row.get(1)?,
                        kind: row.get(2)?,
                        available: row.get(3)?,
                        copy: row.get(4)?,
                        version: RecipeVersion {
                            variant: row.get(5)?,
                            revision: row.get(6)?,
                        },
                        saved: row.get(7)?,
                        recipe: None,
                        error: row.get(9)?,
                        exif: PhotoExif::from_row(row, 10)?,
                    },
                    row.get::<_, String>(8)?,
                ))
            },
        )?;
        let mut items = Vec::with_capacity(limit as usize);
        let mut has_more = false;
        for row in rows {
            if items.len() == limit as usize {
                has_more = true;
                break;
            }
            let (mut item, recipe) = row?;
            if item.error.is_none() {
                item.recipe = Some(from_compose(recipe.as_bytes())?.into());
            }
            items.push(item);
        }
        Ok(Some(FolderPage {
            root: location.root,
            items,
            next_offset: if has_more {
                offset.checked_add(limit)
            } else {
                None
            },
        }))
    }

    pub(super) fn reconcile_folder(&self, path: &Path) -> Result<Option<FolderReconciliation>> {
        let Some(location) = self.locate(path)? else {
            return Ok(None);
        };
        if !location.is_ready() {
            return Ok(None);
        }
        let folder = if location.relative.is_empty() {
            location.canonical.clone()
        } else {
            resolve_relative(&location.canonical, &location.relative)?
        };
        let known = {
            let conn = self.connection()?;
            let mut statement = conn.prepare(
                "SELECT a.id, a.relative_path, a.bytes,
                        CASE WHEN o.asset_id IS NULL THEN a.modified_ns ELSE o.modified_ns END,
                        a.fingerprint, EXISTS(SELECT 1 FROM asset_exif e WHERE e.asset_id = a.id AND e.capture_values_read = 1)
                 FROM asset a LEFT JOIN asset_observation o
                   ON o.asset_id = a.id AND o.installation = ?3 AND o.platform = ?4
                 WHERE a.root_id = ?1 AND a.parent_path = ?2",
            )?;
            statement
                .query_map(
                    params![
                        location.root,
                        location.relative,
                        self.installation,
                        PLATFORM
                    ],
                    |row| {
                        Ok(KnownAsset {
                            id: row.get(0)?,
                            path: row.get(1)?,
                            len: row.get(2)?,
                            modified_ns: row.get(3)?,
                            fingerprint: row.get(4)?,
                            has_exif: row.get(5)?,
                        })
                    },
                )?
                .collect::<rusqlite::Result<Vec<_>>>()?
        };
        let mut report = FolderReconciliation {
            root: location.root.clone(),
            added: 0,
            renamed: 0,
            unavailable: 0,
            warnings: Vec::new(),
            sidecar_conflicts: SidecarConflicts {
                count: 0,
                paths: Vec::new(),
            },
        };
        let observed = if folder.is_dir() {
            inventory::scan_folder(&location.canonical, &folder)?
        } else {
            // Keep offline paths in the database. A later scan can make them available again.
            report
                .warnings
                .push(format!("The catalogue folder {:?} is unavailable.", folder));
            inventory::Inventory {
                root: location.canonical.clone(),
                photos: Vec::new(),
                warnings: Vec::new(),
            }
        };
        report.warnings.extend(observed.warnings);
        let previous: HashMap<_, _> = known
            .iter()
            .map(|asset| (asset.path.as_str(), asset))
            .collect();
        let actual_paths: HashSet<_> = observed
            .photos
            .iter()
            .map(|photo| photo.relative_path.clone())
            .collect();
        let mut stamps = HashMap::new();
        let mut new = Vec::new();
        let mut sidecars = Vec::new();
        for photo in observed.photos {
            if !photo.sidecars.is_empty() {
                sidecars.push((photo.relative_path.clone(), photo.sidecars.clone()));
            }
            if let Some(prior) = previous.get(photo.relative_path.as_str()) {
                match imported_photo::stamp(&location.canonical, &photo.relative_path) {
                    Ok((len, modified)) if len == prior.len && modified == prior.modified_ns => {
                        stamps.insert(prior.id, modified);
                    }
                    Ok(_) => {
                        match imported_photo::identify(&location.canonical, &photo.relative_path) {
                            Ok(identity)
                                if identity.fingerprint.as_slice() == prior.fingerprint =>
                            {
                                stamps.insert(prior.id, identity.modified_ns);
                            }
                            Ok(_) => report.warnings.push(format!(
                                "The contents of {:?} changed. Its saved recipe is preserved.",
                                photo.relative_path
                            )),
                            Err(error) => report
                                .warnings
                                .push(format!("{}: {error:#}", photo.relative_path)),
                        }
                    }
                    Err(error) => report
                        .warnings
                        .push(format!("{}: {error:#}", photo.relative_path)),
                }
            } else {
                let relative = photo.relative_path;
                match imported_photo::read(&location.canonical, relative.clone(), photo.sidecars) {
                    Ok(value) => new.push(value),
                    Err(error) => report.warnings.push(format!("{relative}: {error:#}")),
                }
            }
        }
        let renamed = detect_renames(&known, &actual_paths, &new);
        let mut backfill = Vec::new();
        for asset in known.iter().filter(|asset| !asset.has_exif) {
            let Some(&verified_stamp) = stamps.get(&asset.id) else {
                continue;
            };
            if let Ok(exif) = imported_photo::read_exif(&location.canonical, &asset.path)
                && imported_photo::stamp(&location.canonical, &asset.path).ok()
                    == Some((asset.len, verified_stamp))
            {
                backfill.push((asset, exif));
            }
        }
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, &location, &self.installation)?;
        {
            let mut observe = tx.prepare(
                "INSERT INTO asset_observation(asset_id, installation, platform, available, modified_ns)
                 SELECT a.id, ?2, ?3, ?4, ?5 FROM asset a LEFT JOIN asset_observation o
                   ON o.asset_id = a.id AND o.installation = ?2 AND o.platform = ?3
                 WHERE a.id = ?1 AND a.relative_path = ?6
                   AND (CASE WHEN o.asset_id IS NULL THEN a.modified_ns ELSE o.modified_ns END) IS ?7
                 ON CONFLICT(asset_id, installation, platform)
                 DO UPDATE SET available = excluded.available, modified_ns = excluded.modified_ns",
            )?;
            for asset in &known {
                let stamp = stamps.get(&asset.id);
                observe.execute(params![
                    asset.id,
                    self.installation,
                    PLATFORM,
                    stamp.is_some(),
                    stamp.copied().unwrap_or(asset.modified_ns),
                    asset.path,
                    asset.modified_ns,
                ])?;
            }
        }
        for (asset, exif) in backfill {
            store_matching(&tx, asset.id, &asset.fingerprint, &exif)?;
        }
        for photo in new {
            let exists: Option<i64> = tx
                .query_row(
                    "SELECT id FROM asset WHERE root_id = ?1 AND relative_path = ?2",
                    params![location.root, photo.relative_path],
                    |row| row.get(0),
                )
                .optional()?;
            if exists.is_some() {
                continue;
            }
            if let Some(&prior) = renamed.get(photo.relative_path.as_str()) {
                let known_same: i64 = tx.query_row(
                    "SELECT count(*) FROM asset WHERE root_id = ?1 AND fingerprint = ?2",
                    params![location.root, &photo.identity.fingerprint[..]],
                    |row| row.get(0),
                )?;
                if known_same == 1 {
                    let moved = tx.execute(
                        "UPDATE asset SET relative_path = ?2, parent_path = ?3, filename = ?4,
                         filename_folded = ?5, modified_ns = ?6, available = 1
                         WHERE id = ?1 AND relative_path = ?7
                           AND EXISTS(SELECT 1 FROM asset_observation o
                             WHERE o.asset_id = ?1 AND o.installation = ?8 AND o.platform = ?9
                               AND o.available = 0 AND o.modified_ns IS ?10)",
                        params![
                            prior.id,
                            photo.relative_path,
                            photo.parent,
                            photo.filename,
                            photo.filename.to_lowercase(),
                            photo.identity.modified_ns,
                            prior.path,
                            self.installation,
                            PLATFORM,
                            prior.modified_ns,
                        ],
                    )?;
                    if moved == 1 {
                        photo.exif.store(&tx, prior.id)?;
                        super::text_search::refresh_text_asset(&tx, prior.id)?;
                        tx.execute(
                            "DELETE FROM asset_observation WHERE asset_id = ?1",
                            [prior.id],
                        )?;
                        report.renamed += 1;
                        continue;
                    }
                }
            }
            store_photo(&tx, &location.root, photo)?;
            report.added += 1;
        }
        tx.execute(
            "UPDATE variant SET deleted_at = NULL, revision = revision + 1
             WHERE copy_number = 0 AND deleted_at IS NOT NULL AND asset_id IN (
               SELECT a.id FROM asset a LEFT JOIN asset_observation o
                 ON o.asset_id = a.id AND o.installation = ?3 AND o.platform = ?4
               WHERE a.root_id = ?1 AND a.parent_path = ?2 AND COALESCE(o.available, a.available) = 1
             )",
            params![location.root, location.relative, self.installation, PLATFORM],
        )?;
        report.unavailable = tx.query_row(
            "SELECT count(*) FROM asset a LEFT JOIN asset_observation o
               ON o.asset_id = a.id AND o.installation = ?3 AND o.platform = ?4
             JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
             WHERE a.root_id = ?1 AND a.parent_path = ?2 AND COALESCE(o.available, a.available) = 0",
            params![location.root, location.relative, self.installation, PLATFORM],
            |row| row.get(0),
        )?;
        tx.commit()?;
        drop(conn);
        report.sidecar_conflicts =
            self.record_sidecar_conflicts(&location, sidecars, &mut report.warnings)?;
        Ok(Some(report))
    }
}

fn detect_renames<'a>(
    previous: &'a [KnownAsset],
    present: &HashSet<String>,
    new: &[ImportedPhoto],
) -> HashMap<String, &'a KnownAsset> {
    let mut candidates = HashMap::<&[u8], Vec<&KnownAsset>>::new();
    for old in previous {
        if !present.contains(&old.path) {
            candidates.entry(&old.fingerprint).or_default().push(old);
        }
    }
    let mut new_counts = HashMap::new();
    for photo in new {
        *new_counts
            .entry(photo.identity.fingerprint)
            .or_insert(0usize) += 1;
    }
    new.iter()
        .filter_map(|photo| {
            let previous = candidates.get(photo.identity.fingerprint.as_slice())?;
            (previous.len() == 1 && new_counts[&photo.identity.fingerprint] == 1)
                .then(|| (photo.relative_path.clone(), previous[0]))
        })
        .collect()
}
