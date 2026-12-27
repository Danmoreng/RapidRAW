use anyhow::{Result, ensure};
use rusqlite::{Connection, TransactionBehavior, params};
use serde::Serialize;

use super::Catalog;

#[derive(Serialize)]
pub(super) struct Album {
    id: i64,
    name: String,
    photos: i64,
}

impl Catalog {
    pub(super) fn albums(&self) -> Result<Vec<Album>> {
        let conn = self.connection()?;
        let mut query = conn.prepare(
            "SELECT a.id, a.name, count(original.id) FROM album a
             LEFT JOIN album_member m ON m.album_id = a.id
             LEFT JOIN variant v ON v.id = m.variant_id AND v.deleted_at IS NULL
             LEFT JOIN variant original ON original.asset_id = v.asset_id AND original.copy_number = 0 AND original.deleted_at IS NULL
             GROUP BY a.id ORDER BY a.canonical_name, a.id",
        )?;
        let rows = query.query_map([], |row| {
            Ok(Album {
                id: row.get(0)?,
                name: row.get(1)?,
                photos: row.get(2)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(super) fn create_album(&self, name: &str) -> Result<i64> {
        let name = album_name(name)?;
        let conn = self.connection()?;
        let changed = conn.execute(
            "INSERT INTO album(name, canonical_name) VALUES (?1, ?2)
             ON CONFLICT(canonical_name) DO NOTHING",
            params![name, name.to_lowercase()],
        )?;
        ensure!(changed == 1, "An album with this name already exists.");
        Ok(conn.last_insert_rowid())
    }

    pub(super) fn rename_album(&self, album: i64, name: &str) -> Result<()> {
        let name = album_name(name)?;
        let conn = self.connection()?;
        let changed = conn.execute(
            "UPDATE OR IGNORE album SET name = ?2, canonical_name = ?3 WHERE id = ?1",
            params![album, name, name.to_lowercase()],
        )?;
        ensure!(
            changed == 1,
            "The album is missing or this name is already in use."
        );
        Ok(())
    }

    pub(super) fn delete_album(&self, album: i64) -> Result<()> {
        let conn = self.connection()?;
        ensure!(
            conn.execute("DELETE FROM album WHERE id = ?1", [album])? == 1,
            "The album no longer exists."
        );
        Ok(())
    }

    pub(super) fn change_album(&self, album: i64, variants: Vec<i64>, add: bool) -> Result<usize> {
        ensure!(
            !variants.is_empty() && variants.len() <= 50_000,
            "Invalid album selection."
        );
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_album(&tx, album)?;
        let mut changed = 0;
        if add {
            let mut position = tx.query_row(
                "SELECT COALESCE(max(position) + 1, 0) FROM album_member WHERE album_id = ?1",
                [album],
                |row| row.get::<_, i64>(0),
            )?;
            let mut valid = tx.prepare(
                "SELECT EXISTS(SELECT 1 FROM variant WHERE id = ?1 AND deleted_at IS NULL)",
            )?;
            let mut insert = tx.prepare(
                "INSERT INTO album_member(album_id, variant_id, position) VALUES (?1, ?2, ?3)
                 ON CONFLICT(album_id, variant_id) DO NOTHING",
            )?;
            for variant in variants {
                ensure!(
                    valid.query_row([variant], |row| row.get::<_, bool>(0))?,
                    "A selected photo no longer exists."
                );
                let added = insert.execute(params![album, variant, position])?;
                changed += added;
                position += added as i64;
            }
        } else {
            let mut remove =
                tx.prepare("DELETE FROM album_member WHERE album_id = ?1 AND variant_id = ?2")?;
            for variant in variants {
                changed += remove.execute(params![album, variant])?;
            }
        }
        tx.commit()?;
        Ok(changed)
    }
}

pub(super) fn require_album(conn: &Connection, album: i64) -> Result<()> {
    let exists: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM album WHERE id = ?1)",
        [album],
        |row| row.get(0),
    )?;
    ensure!(exists, "The album no longer exists.");
    Ok(())
}

fn album_name(name: &str) -> Result<&str> {
    let name = name.trim();
    ensure!(
        !name.is_empty() && name.chars().count() <= 96 && !name.chars().any(char::is_control),
        "Enter an album name up to 96 characters."
    );
    Ok(name)
}
