use std::path::{Path, PathBuf};

use anyhow::{Context, Result, ensure};
use rusqlite::{OptionalExtension, Transaction, TransactionBehavior, params};
use serde::Serialize;

use crate::sidecar::Flag;

use super::{
    Catalog, PLATFORM,
    imported_photo::{self, ImportedPhoto, color_code},
    inventory::{self, SidecarFile},
};

const QUEUE_CHUNK: usize = 128;
const MAX_IMPORT_BATCH: usize = 32;

#[derive(Serialize)]
pub(super) struct ImportStatus {
    root: String,
    phase: String,
    photos: i64,
    completed: i64,
    blocked: i64,
    variants: i64,
    archived_sidecars: i64,
    unusable_recipes: i64,
    warnings: Vec<String>,
    errors: Vec<ImportError>,
}

#[derive(Serialize)]
struct ImportError {
    path: String,
    error: String,
}

struct Pending {
    path: String,
    sidecars: Vec<SidecarFile>,
}

struct Binding {
    root: String,
    phase: String,
    canonical_path: PathBuf,
}

impl Catalog {
    pub(super) fn begin_import(&self, path: &Path, label: Option<&str>) -> Result<ImportStatus> {
        let canonical = inventory::canonical_root(path)?;
        let canonical_text = canonical
            .to_str()
            .context("The folder path is not UTF-8.")?;
        let displayed = if path.is_absolute() { path } else { &canonical };
        let displayed = displayed
            .to_str()
            .context("The folder path is not UTF-8.")?;
        let label = label
            .map(str::trim)
            .filter(|value| !value.is_empty())
            .or_else(|| canonical.file_name().and_then(|name| name.to_str()))
            .unwrap_or("Photos");
        let binding = self.import_binding(canonical_text, displayed, label)?;
        if binding.phase != "enumerating" {
            return self.import_status(&binding.root);
        }
        let listing = inventory::scan(&binding.canonical_path)?;
        for chunk in listing.photos.chunks(QUEUE_CHUNK) {
            let mut conn = self.connection()?;
            let transaction = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            if phase(&transaction, &binding.root)? != "enumerating" {
                break;
            }
            {
                let mut statement = transaction.prepare(
                    "INSERT OR IGNORE INTO migration_item(root_id, relative_path, sidecars)
                     VALUES (?1, ?2, ?3)",
                )?;
                for asset in chunk {
                    statement.execute(params![
                        binding.root,
                        asset.relative_path,
                        serde_json::to_string(&asset.sidecars)?
                    ])?;
                }
            }
            transaction.commit()?;
        }
        self.connection()?.execute(
            "UPDATE library_root SET phase = 'importing', discovery_warnings = ?2
             WHERE id = ?1 AND phase = 'enumerating'",
            params![binding.root, serde_json::to_string(&listing.warnings)?],
        )?;
        self.import_status(&binding.root)
    }

    fn import_binding(&self, canonical: &str, displayed: &str, label: &str) -> Result<Binding> {
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let mut existing = tx.prepare(
            "SELECT b.root_id, r.phase, b.canonical_path
             FROM root_binding b JOIN library_root r ON r.id = b.root_id
             WHERE b.installation = ?1 AND b.platform = ?2",
        )?;
        let choices = existing.query_map(params![self.installation, PLATFORM], |row| {
            let path: String = row.get(2)?;
            Ok(Binding {
                root: row.get(0)?,
                phase: row.get(1)?,
                canonical_path: PathBuf::from(path),
            })
        })?;
        for choice in choices {
            let choice = choice?;
            let path = Path::new(canonical);
            if choice.canonical_path == path {
                return Ok(choice);
            }
            ensure!(
                !path.starts_with(&choice.canonical_path)
                    && !choice.canonical_path.starts_with(path),
                "This folder overlaps the existing catalogue root {:?}.",
                choice.canonical_path
            );
        }
        drop(existing);
        let id: String = tx.query_row(
            "INSERT INTO library_root(id, label, phase)
             VALUES (lower(hex(randomblob(16))), ?1, 'enumerating') RETURNING id",
            [label],
            |row| row.get(0),
        )?;
        tx.execute(
            "INSERT INTO root_binding(root_id, installation, platform, path, canonical_path)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![id, self.installation, PLATFORM, displayed, canonical],
        )?;
        tx.commit()?;
        Ok(Binding {
            root: id,
            phase: "enumerating".into(),
            canonical_path: PathBuf::from(canonical),
        })
    }

    fn bound_root(&self, root: &str) -> Result<Binding> {
        let conn = self.connection()?;
        bound_root(&conn, root, &self.installation)
    }

    pub(super) fn import_batch(&self, root: &str, limit: usize) -> Result<ImportStatus> {
        ensure!(
            (1..=MAX_IMPORT_BATCH).contains(&limit),
            "Invalid catalogue import batch size."
        );
        let binding = self.bound_root(root)?;
        if binding.phase == "ready" {
            return self.import_status(root);
        }
        ensure!(
            binding.phase == "importing",
            "Complete photo discovery before importing recipes."
        );
        let pending = self.next_batch(root, limit)?;
        for next in pending {
            let loaded =
                imported_photo::read(&binding.canonical_path, next.path.clone(), next.sidecars);
            let mut conn = self.connection()?;
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            if phase(&tx, root)? == "ready" {
                break;
            }
            let claimed = tx.execute(
                "UPDATE migration_item SET state = 'done', error = NULL
                 WHERE root_id = ?1 AND relative_path = ?2 AND state = 'pending'",
                params![root, next.path],
            )?;
            if claimed == 0 {
                continue;
            }
            match loaded {
                Ok(photo) => store_photo(&tx, root, photo)?,
                Err(error) => {
                    tx.execute(
                        "UPDATE migration_item SET state = 'blocked', error = ?3
                         WHERE root_id = ?1 AND relative_path = ?2",
                        params![root, next.path, format!("{error:#}")],
                    )?;
                }
            }
            tx.commit()?;
        }
        self.import_status(root)
    }

    fn next_batch(&self, root: &str, limit: usize) -> Result<Vec<Pending>> {
        let conn = self.connection()?;
        let mut statement = conn.prepare(
            "SELECT relative_path, sidecars FROM migration_item
             WHERE root_id = ?1 AND state = 'pending' ORDER BY relative_path LIMIT ?2",
        )?;
        let rows = statement.query_map(params![root, limit as i64], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        let mut queue = Vec::new();
        for row in rows {
            let (path, sidecars) = row?;
            queue.push(Pending {
                path,
                sidecars: serde_json::from_str(&sidecars)?,
            });
        }
        Ok(queue)
    }

    pub(super) fn retry_import(&self, root: &str) -> Result<ImportStatus> {
        let binding = self.bound_root(root)?;
        ensure!(
            binding.phase == "importing",
            "This catalogue root has no pending import."
        );
        self.connection()?.execute(
            "UPDATE migration_item SET state = 'pending', error = NULL
             WHERE root_id = ?1 AND state = 'blocked'",
            [root],
        )?;
        self.import_status(root)
    }

    pub(super) fn import_status(&self, root: &str) -> Result<ImportStatus> {
        let conn = self.connection()?;
        let binding = bound_root(&conn, root, &self.installation)?;
        let warning_json: String = conn.query_row(
            "SELECT discovery_warnings FROM library_root WHERE id = ?1",
            [root],
            |row| row.get(0),
        )?;
        let (photos, completed, blocked) = conn.query_row(
            "SELECT count(*), count(*) FILTER (WHERE state = 'done'),
                count(*) FILTER (WHERE state = 'blocked') FROM migration_item WHERE root_id = ?1",
            [root],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        let (variants, unusable_recipes) = conn.query_row(
            "SELECT count(v.id), count(v.render_error)
             FROM variant v JOIN asset a ON a.id = v.asset_id WHERE a.root_id = ?1",
            [root],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let archived_sidecars = conn.query_row(
            "SELECT count(i.id) FROM imported_sidecar i JOIN variant v ON v.id = i.variant_id
             JOIN asset a ON a.id = v.asset_id WHERE a.root_id = ?1",
            [root],
            |row| row.get(0),
        )?;
        let mut errors = conn.prepare(
            "SELECT relative_path, error
             FROM migration_item WHERE root_id = ?1 AND error IS NOT NULL
             UNION ALL
             SELECT a.relative_path, v.render_error FROM variant v JOIN asset a ON a.id = v.asset_id
             WHERE a.root_id = ?1 AND v.render_error IS NOT NULL
             ORDER BY relative_path LIMIT 50",
        )?;
        let errors = errors
            .query_map([root], |row| {
                Ok(ImportError {
                    path: row.get(0)?,
                    error: row.get(1)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(ImportStatus {
            root: root.to_owned(),
            phase: binding.phase,
            photos,
            completed,
            blocked,
            variants,
            archived_sidecars,
            unusable_recipes,
            warnings: serde_json::from_str(&warning_json)?,
            errors,
        })
    }

    pub(super) fn activate_root(&self, root: &str) -> Result<ImportStatus> {
        {
            let mut conn = self.connection()?;
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            let binding = bound_root(&tx, root, &self.installation)?;
            if binding.phase != "ready" {
                ensure!(
                    binding.phase == "importing",
                    "Complete catalogue discovery before activation."
                );
                let complete: bool = tx.query_row(
                    "SELECT NOT EXISTS(SELECT 1 FROM migration_item WHERE root_id = ?1 AND state != 'done')
                       AND (SELECT count(*) FROM migration_item WHERE root_id = ?1)
                         = (SELECT count(*) FROM asset a JOIN variant v ON v.asset_id = a.id
                            WHERE a.root_id = ?1 AND v.copy_number = 0)",
                    [root], |row| row.get(0),
                )?;
                ensure!(
                    complete,
                    "Complete or retry all photo imports before activation."
                );
                tx.execute(
                    "UPDATE library_root SET phase = 'ready' WHERE id = ?1",
                    [root],
                )?;
            }
            tx.commit()?;
        }
        self.import_status(root)
    }
}

fn phase(connection: &rusqlite::Connection, root: &str) -> Result<String> {
    connection
        .query_row(
            "SELECT phase FROM library_root WHERE id = ?1",
            [root],
            |row| row.get(0),
        )
        .optional()?
        .context("The catalogue root could not be found.")
}

fn bound_root(
    connection: &rusqlite::Connection,
    root: &str,
    installation: &str,
) -> Result<Binding> {
    connection.query_row(
        "SELECT r.id, r.phase, b.canonical_path FROM library_root r JOIN root_binding b ON b.root_id = r.id
         WHERE r.id = ?1 AND b.installation = ?2 AND b.platform = ?3",
        params![root, installation, PLATFORM],
        |row| {
            let path: String = row.get(2)?;
            Ok(Binding { root: row.get(0)?, phase: row.get(1)?, canonical_path: PathBuf::from(path) })
        },
    ).optional()?.context("The catalogue root has no binding on this installation.")
}

pub(super) fn store_photo(tx: &Transaction<'_>, root: &str, photo: ImportedPhoto) -> Result<()> {
    let asset = tx.query_row(
        "INSERT INTO asset(root_id, relative_path, parent_path, filename, kind, bytes, modified_ns, fingerprint, filename_folded)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) RETURNING id",
        params![
            root, photo.relative_path, photo.parent, photo.filename, photo.kind,
            photo.identity.bytes, photo.identity.modified_ns, &photo.identity.fingerprint[..],
            photo.filename.to_lowercase(),
        ],
        |row| row.get::<_, i64>(0),
    )?;
    photo.exif.store(tx, asset)?;
    for variant in photo.variants {
        let id: i64 = tx.query_row(
            "INSERT INTO variant(asset_id, copy_number, legacy_copy_key, saved_recipe, recipe_json,
                render_error, rating, flag, color_label)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) RETURNING id",
            params![
                asset,
                variant.copy_number,
                variant.legacy_key,
                variant.was_saved,
                serde_json::to_string(&variant.recipe)?,
                variant.error,
                variant.recipe.rating,
                Flag::code(variant.recipe.flag),
                color_code(variant.recipe.organization.color_label),
            ],
            |row| row.get(0),
        )?;
        for source in variant.sources {
            tx.execute(
                "INSERT INTO imported_sidecar(variant_id, relative_path, format, fingerprint,
                    payload, selected_recipe, imported_revision)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, 1)",
                params![
                    id,
                    source.relative_path,
                    source.format.as_str(),
                    &source.fingerprint[..],
                    source.payload,
                    source.selected_recipe
                ],
            )?;
        }
        for tag in variant.tags {
            tx.execute(
                "INSERT OR IGNORE INTO assigned_tag(variant_id, canonical, label, provenance, accepted)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![id, tag.label.to_lowercase(), tag.label, tag.provenance, tag.accepted],
            )?;
        }
        super::text_search::refresh_text_variant(tx, id)?;
    }
    Ok(())
}
