use std::collections::BTreeSet;

use anyhow::{Context, Result, ensure};
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};

use super::Catalog;

#[derive(Default, Deserialize, Serialize)]
pub(super) struct PhotoDescription {
    title: Option<String>,
    author: Option<String>,
    copyright: Option<String>,
    comment: Option<String>,
}

impl Catalog {
    pub(super) fn photo_description(&self, variant: i64) -> Result<PhotoDescription> {
        let conn = self.connection()?;
        Ok(conn
            .query_row(
                "SELECT d.title, d.author, d.copyright, d.comment
             FROM variant v LEFT JOIN asset_description d ON d.asset_id = v.asset_id
             WHERE v.id = ?1 AND v.deleted_at IS NULL",
                [variant],
                |row| {
                    Ok(PhotoDescription {
                        title: row.get(0)?,
                        author: row.get(1)?,
                        copyright: row.get(2)?,
                        comment: row.get(3)?,
                    })
                },
            )
            .optional()?
            .unwrap_or_default())
    }

    pub(super) fn update_photo_description(
        &self,
        variants: Vec<i64>,
        fields: PhotoDescription,
    ) -> Result<usize> {
        let changes = [
            &fields.title,
            &fields.author,
            &fields.copyright,
            &fields.comment,
        ];
        ensure!(
            !variants.is_empty()
                && changes.iter().any(|field| field.is_some())
                && changes
                    .into_iter()
                    .flatten()
                    .all(|value| value.len() <= 16_384 && !value.contains('\0')),
            "Invalid descriptive metadata."
        );
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let mut assets = BTreeSet::new();
        {
            let mut lookup = tx.prepare(
                "SELECT asset_id FROM variant WHERE id = ?1 AND deleted_at IS NULL",
            )?;
            for variant in variants {
                let asset = lookup
                    .query_row([variant], |row| row.get::<_, i64>(0))
                    .optional()?
                    .context("A selected photo is no longer in this catalogue.")?;
                assets.insert(asset);
            }
        }
        {
            let mut update = tx.prepare(
                "INSERT INTO asset_description(asset_id, title, author, copyright, comment)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(asset_id) DO UPDATE SET
                   title = coalesce(excluded.title, title), author = coalesce(excluded.author, author),
                   copyright = coalesce(excluded.copyright, copyright), comment = coalesce(excluded.comment, comment)",
            )?;
            for asset in &assets {
                update.execute(params![
                    asset,
                    fields.title,
                    fields.author,
                    fields.copyright,
                    fields.comment
                ])?;
            }
        }
        tx.commit()?;
        Ok(assets.len())
    }
}
