use anyhow::{Result, ensure};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};

use super::{
    Catalog, PLATFORM,
    albums::require_album,
    exif::{ExifFilter, PhotoExif},
};

#[derive(Default, Deserialize)]
#[serde(default)]
pub(super) struct MetadataFilter {
    album: Option<i64>,
    minimum_rating: u8,
    flag: Option<u8>,
    hide_rejected: bool,
    color_label: Option<u8>,
    query: String,
    #[serde(flatten)]
    exif: ExifFilter,
}

#[derive(Serialize)]
pub(super) struct MetadataPage {
    items: Vec<MetadataHit>,
    next_offset: Option<u32>,
}

#[derive(Serialize)]
struct MetadataHit {
    variant: i64,
    copy: u32,
    folder: String,
    relative: String,
    available: bool,
    exif: PhotoExif,
}

impl Catalog {
    pub(super) fn list_metadata(
        &self,
        offset: u32,
        limit: u32,
        filter: MetadataFilter,
    ) -> Result<MetadataPage> {
        ensure!(
            (1..=128).contains(&limit)
                && filter.query.len() <= 2048
                && filter.minimum_rating <= 5
                && filter.flag.is_none_or(|flag| flag <= 2)
                && filter.color_label.is_none_or(|label| label <= 5),
            "Invalid catalogue search."
        );
        filter.exif.validate()?;
        let conn = self.connection()?;
        if let Some(album) = filter.album {
            require_album(&conn, album)?;
        }
        let literal = filter.query.trim().to_lowercase();
        let text = literal
            .split_whitespace()
            .filter(|token| token.chars().any(char::is_alphanumeric))
            .map(|token| format!("\"{}\"", token.replace('"', "\"\"")))
            .collect::<Vec<_>>()
            .join(" AND ");
        let mut statement = conn.prepare(
            "SELECT v.id, v.copy_number, b.path, a.relative_path,
                    COALESCE(o.available, a.available), e.capture_date, e.camera, e.lens
             FROM variant v JOIN asset a ON a.id = v.asset_id
             JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
             JOIN root_binding b ON b.root_id = a.root_id AND b.installation = ?1 AND b.platform = ?2
             LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
             LEFT JOIN asset_exif e ON e.asset_id = a.id
             LEFT JOIN album_member m ON m.album_id = ?3 AND m.variant_id = v.id
             WHERE v.deleted_at IS NULL AND (?3 IS NULL OR m.album_id IS NOT NULL)
               AND v.rating >= ?4 AND (?5 IS NULL OR v.flag = ?5) AND (NOT ?6 OR v.flag != 2)
               AND (?7 IS NULL OR v.color_label = ?7)
               AND (?8 IS NULL OR e.capture_date = ?8)
               AND (?9 IS NULL OR e.camera = ?9) AND (?10 IS NULL OR e.lens = ?10)
               AND (?11 = '' OR instr(a.filename_folded, ?11) > 0 OR instr(e.capture_date, ?11) > 0
                            OR instr(lower(e.camera), ?11) > 0 OR instr(lower(e.lens), ?11) > 0
                            OR EXISTS (SELECT 1 FROM assigned_tag t WHERE t.variant_id = v.id
                                       AND t.accepted = 1 AND instr(t.canonical, ?11) > 0)
                            OR v.id IN (SELECT rowid FROM variant_text WHERE variant_text MATCH ?12))
             ORDER BY m.position, a.filename_folded, a.filename, v.copy_number, v.id
             LIMIT ?13 OFFSET ?14",
        )?;
        let mut items = statement
            .query_map(
                params![
                    self.installation,
                    PLATFORM,
                    filter.album,
                    filter.minimum_rating,
                    filter.flag,
                    filter.hide_rejected,
                    filter.color_label,
                    filter.exif.capture_date,
                    filter.exif.camera,
                    filter.exif.lens,
                    literal,
                    if text.is_empty() { "\"\"" } else { &text },
                    limit + 1,
                    offset,
                ],
                |row| {
                    Ok(MetadataHit {
                        variant: row.get(0)?,
                        copy: row.get(1)?,
                        folder: row.get(2)?,
                        relative: row.get(3)?,
                        available: row.get(4)?,
                        exif: PhotoExif {
                            capture_date: row.get(5)?,
                            camera: row.get(6)?,
                            lens: row.get(7)?,
                        },
                    })
                },
            )?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut next_offset = None;
        if items.len() > limit as usize {
            items.pop();
            next_offset = offset.checked_add(limit);
        }
        Ok(MetadataPage { items, next_offset })
    }
}

pub(super) fn refresh_text_variant(conn: &Connection, variant: i64) -> Result<()> {
    conn.execute(
        "INSERT OR REPLACE INTO variant_text(rowid, filename, tags, camera, lens)
         SELECT id, filename, tags, camera, lens FROM variant_search_text WHERE id = ?1",
        [variant],
    )?;
    Ok(())
}

pub(super) fn refresh_text_asset(conn: &Connection, asset: i64) -> Result<()> {
    conn.execute(
        "INSERT OR REPLACE INTO variant_text(rowid, filename, tags, camera, lens)
         SELECT id, filename, tags, camera, lens FROM variant_search_text WHERE asset_id = ?1",
        [asset],
    )?;
    Ok(())
}
