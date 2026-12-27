use anyhow::Result;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::Serialize;

use super::{
    Catalog, PLATFORM,
    imported_photo::{ArchivedSidecar, archive},
    inventory::{SidecarFile, VariantKey},
    recipes::{LocatedPath, require_binding},
};

#[derive(Serialize)]
pub(super) struct SidecarConflicts {
    pub count: i64,
    pub paths: Vec<String>,
}

impl Catalog {
    pub(super) fn record_sidecar_conflicts(
        &self,
        location: &LocatedPath,
        candidates: Vec<(String, Vec<SidecarFile>)>,
        warnings: &mut Vec<String>,
    ) -> Result<SidecarConflicts> {
        for (photo, sidecars) in candidates {
            for sidecar in sidecars {
                let key = sidecar.variant.clone();
                let name = sidecar.relative_path.clone();
                match archive(&location.canonical, sidecar) {
                    Ok(source) => self.record_sidecar(location, &photo, key, source)?,
                    Err(error) => warnings.push(format!("{name}: {error:#}")),
                }
            }
        }
        let conn = self.connection()?;
        require_binding(&conn, location, &self.installation)?;
        let mut query = conn.prepare(
            "SELECT c.relative_path, count(*) OVER () FROM sidecar_conflict c
             JOIN asset a ON c.asset_id = a.id
             JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
             WHERE a.root_id = ?1 AND a.parent_path = ?2
             ORDER BY c.id DESC LIMIT 5",
        )?;
        let mut rows = query.query(params![location.root, location.relative])?;
        let mut paths = Vec::new();
        let mut count = 0;
        while let Some(row) = rows.next()? {
            paths.push(row.get(0)?);
            count = row.get(1)?;
        }
        Ok(SidecarConflicts { count, paths })
    }

    fn record_sidecar(
        &self,
        location: &LocatedPath,
        photo: &str,
        key: VariantKey,
        source: ArchivedSidecar,
    ) -> Result<()> {
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, location, &self.installation)?;
        let asset: Option<i64> = tx
            .query_row(
                "SELECT a.id FROM asset a LEFT JOIN asset_observation o
                   ON o.asset_id = a.id AND o.installation = ?3 AND o.platform = ?4
                 WHERE a.root_id = ?1 AND a.relative_path = ?2 AND COALESCE(o.available, a.available) = 1",
                params![location.root, photo, self.installation, PLATFORM],
                |row| row.get(0),
            )
            .optional()?;
        let Some(asset) = asset else {
            return Ok(());
        };
        let variant = stored_variant(&tx, asset, key)?;
        let known: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM imported_sidecar WHERE variant_id = ?1 AND format = ?2 AND fingerprint = ?3)
                  OR EXISTS(SELECT 1 FROM sidecar_conflict WHERE asset_id = ?4 AND format = ?2
                              AND fingerprint = ?3 AND relative_path = ?5)",
            params![
                variant.map(|(id, _)| id), source.format.as_str(), &source.fingerprint[..],
                asset, source.relative_path,
            ],
            |row| row.get(0),
        )?;
        if !known {
            tx.execute(
                "INSERT OR IGNORE INTO sidecar_conflict(
                   asset_id, variant_id, format, relative_path, fingerprint, payload, catalogue_revision
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                params![
                    asset, variant.map(|(id, _)| id), source.format.as_str(), source.relative_path,
                    &source.fingerprint[..], source.payload, variant.map(|(_, revision)| revision),
                ],
            )?;
        }
        tx.commit()?;
        Ok(())
    }
}

fn stored_variant(conn: &Connection, asset: i64, key: VariantKey) -> Result<Option<(i64, i64)>> {
    let (copy, legacy) = match key {
        VariantKey::Original => (Some(0), None),
        VariantKey::Compose(copy) => (Some(copy), None),
        VariantKey::Rapidraw(key) => (None, Some(key)),
    };
    Ok(conn.query_row(
        "SELECT id, revision FROM variant WHERE asset_id = ?1 AND (copy_number = ?2 OR legacy_copy_key = ?3)",
        params![asset, copy, legacy],
        |row| Ok((row.get(0)?, row.get(1)?)),
    ).optional()?)
}
