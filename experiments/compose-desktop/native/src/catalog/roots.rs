use std::{
    collections::HashSet,
    fs,
    io::ErrorKind,
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::Serialize;

use super::{
    Catalog, PLATFORM,
    imported_photo::{FileIdentity, identify_file, stamp},
    inventory::{canonical_root, resolve_relative},
};

const MISSING_EXAMPLES: usize = 16;

#[derive(PartialEq, Eq)]
struct RootAsset {
    id: i64,
    path: String,
    fingerprint: Vec<u8>,
}

#[derive(Serialize)]
pub(super) struct RelinkedRoot {
    root: String,
    path: String,
    matched: usize,
    missing: usize,
    missing_examples: Vec<String>,
}

impl Catalog {
    pub(super) fn relink_root(
        &self,
        root: &str,
        path: &Path,
        allow_missing: bool,
    ) -> Result<RelinkedRoot> {
        let canonical = canonical_root(path)?;
        let displayed = if path.is_absolute() { path } else { &canonical };
        let displayed = displayed
            .to_str()
            .context("The folder path is not UTF-8.")?;
        let canonical_text = canonical
            .to_str()
            .context("The folder path is not UTF-8.")?;
        let (assets, prior_binding) = {
            let conn = self.connection()?;
            require_ready(&conn, root)?;
            check_overlap(&conn, root, &self.installation, &canonical)?;
            (
                root_assets(&conn, root)?,
                binding(&conn, root, &self.installation)?,
            )
        };

        let mut matched = 0;
        let mut missing = 0;
        let mut missing_examples = Vec::new();
        let mut verified = Vec::<Option<FileIdentity>>::with_capacity(assets.len());
        let mut locations = HashSet::new();
        for asset in &assets {
            let candidate = resolve_relative(&canonical, &asset.path)?;
            match fs::symlink_metadata(&candidate) {
                Ok(metadata) => {
                    ensure!(
                        metadata.is_file(),
                        "Expected a regular photo at {:?}.",
                        asset.path
                    );
                    let file = fs::canonicalize(&candidate)?;
                    ensure!(
                        file.starts_with(&canonical) && locations.insert(file.clone()),
                        "The path {:?} leaves the folder or resolves to another catalogue photo.",
                        asset.path
                    );
                    let identity = identify_file(&file)?;
                    ensure!(
                        identity.fingerprint.as_slice() == asset.fingerprint,
                        "The contents of {:?} do not match the saved catalogue photo.",
                        asset.path
                    );
                    matched += 1;
                    verified.push(Some(identity));
                }
                Err(error) if error.kind() == ErrorKind::NotFound => {
                    ensure!(allow_missing, "The new folder is missing {:?}.", asset.path);
                    missing += 1;
                    if missing_examples.len() < MISSING_EXAMPLES {
                        missing_examples.push(asset.path.clone());
                    }
                    verified.push(None);
                }
                Err(error) => {
                    return Err(error)
                        .with_context(|| format!("Could not access {:?}.", candidate));
                }
            }
        }
        ensure!(
            matched > 0 || assets.is_empty(),
            "None of the catalogue photos were found in the new folder."
        );
        ensure!(
            canonical_root(path)? == canonical,
            "The new folder changed during verification."
        );
        for (asset, identity) in assets.iter().zip(&verified) {
            if let Some(identity) = identity {
                ensure!(
                    stamp(&canonical, &asset.path)? == (identity.bytes, identity.modified_ns),
                    "The photo {:?} changed during verification.",
                    asset.path
                );
            }
        }

        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_ready(&tx, root)?;
        check_overlap(&tx, root, &self.installation, &canonical)?;
        ensure!(
            binding(&tx, root, &self.installation)? == prior_binding
                && root_assets(&tx, root)? == assets,
            "The catalogue root changed during verification. Try relinking again."
        );
        tx.execute(
            "INSERT INTO root_binding(root_id, installation, platform, path, canonical_path)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(root_id, installation, platform)
             DO UPDATE SET path = excluded.path, canonical_path = excluded.canonical_path",
            params![root, self.installation, PLATFORM, displayed, canonical_text],
        )?;
        {
            let mut update = tx.prepare(
                "INSERT INTO asset_observation(asset_id, installation, platform, available, modified_ns)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(asset_id, installation, platform)
                 DO UPDATE SET available = excluded.available, modified_ns = excluded.modified_ns",
            )?;
            for (asset, identity) in assets.iter().zip(verified) {
                update.execute(params![
                    asset.id,
                    self.installation,
                    PLATFORM,
                    identity.is_some(),
                    identity.and_then(|value| value.modified_ns),
                ])?;
            }
        }
        tx.commit()?;
        Ok(RelinkedRoot {
            root: root.to_owned(),
            path: displayed.to_owned(),
            matched,
            missing,
            missing_examples,
        })
    }
}

fn root_assets(conn: &Connection, root: &str) -> Result<Vec<RootAsset>> {
    let mut query = conn.prepare(
        "SELECT a.id, a.relative_path, a.fingerprint FROM asset a
         JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
         WHERE a.root_id = ?1 ORDER BY a.id",
    )?;
    let rows = query.query_map([root], |row| {
        Ok(RootAsset {
            id: row.get(0)?,
            path: row.get(1)?,
            fingerprint: row.get(2)?,
        })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

fn require_ready(conn: &Connection, root: &str) -> Result<()> {
    let ready: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM library_root WHERE id = ?1 AND phase = 'ready')",
        [root],
        |row| row.get(0),
    )?;
    ensure!(ready, "Only a completed catalogue root can be relinked.");
    Ok(())
}

fn binding(conn: &Connection, root: &str, installation: &str) -> Result<Option<(String, String)>> {
    Ok(conn
        .query_row(
            "SELECT path, canonical_path FROM root_binding
         WHERE root_id = ?1 AND installation = ?2 AND platform = ?3",
            params![root, installation, PLATFORM],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?)
}

fn check_overlap(conn: &Connection, root: &str, installation: &str, path: &Path) -> Result<()> {
    let mut query = conn.prepare(
        "SELECT canonical_path FROM root_binding
         WHERE root_id != ?1 AND installation = ?2 AND platform = ?3",
    )?;
    let bindings = query.query_map(params![root, installation, PLATFORM], |row| {
        row.get::<_, String>(0)
    })?;
    for binding in bindings {
        let other = PathBuf::from(binding?);
        ensure!(
            !path.starts_with(&other) && !other.starts_with(path),
            "This folder overlaps the existing catalogue root {:?}.",
            other
        );
    }
    Ok(())
}
