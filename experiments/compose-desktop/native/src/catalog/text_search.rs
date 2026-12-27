use anyhow::{Result, ensure};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use std::path::Path;

use crate::sidecar::from_compose;

use super::{
    Catalog, PLATFORM,
    albums::require_album,
    exif::{ExifFilter, PhotoExif},
    recipes::{RecipeData, RecipeVersion},
};

#[derive(Default, Deserialize)]
#[serde(default)]
pub(super) struct MetadataFilter {
    album: Option<i64>,
    variant: Option<i64>,
    people: Vec<i64>,
    confirmed_only: bool,
    folder: Option<String>,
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
    version: RecipeVersion,
    copy: u32,
    folder: String,
    relative: String,
    available: bool,
    exif: PhotoExif,
    saved: bool,
    recipe: Option<RecipeData>,
    error: Option<String>,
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
        let local = match &filter.folder {
            Some(path) => {
                let Some(location) = self
                    .locate(Path::new(path))?
                    .filter(|location| location.is_ready())
                else {
                    return Ok(MetadataPage {
                        items: Vec::new(),
                        next_offset: None,
                    });
                };
                Some(location)
            }
            None => None,
        };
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
        let people = super::people::filter(&filter.people, filter.confirmed_only);
        let mut statement = conn.prepare(&format!(
            "SELECT v.id, v.copy_number, b.path, a.relative_path,
                    COALESCE(o.available, a.available), e.capture_date, e.camera, e.lens,
                    e.aperture, e.exposure_time, e.iso, e.focal_length,
                    v.revision, v.saved_recipe, v.recipe_json, v.render_error
             FROM variant v JOIN asset a ON a.id = v.asset_id
             JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
             JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
             JOIN root_binding b ON b.root_id = a.root_id AND b.installation = ?1 AND b.platform = ?2
             LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
             LEFT JOIN asset_exif e ON e.asset_id = a.id
             LEFT JOIN asset_description d ON d.asset_id = a.id
             LEFT JOIN album_member m ON m.album_id = ?3 AND m.variant_id = v.id
             WHERE v.deleted_at IS NULL AND (?3 IS NULL OR m.album_id IS NOT NULL)
               AND (?21 IS NULL OR v.id = ?21)
               AND (?15 IS NULL OR (a.root_id = ?15 AND a.parent_path = ?16))
               AND v.rating >= ?4 AND (?5 IS NULL OR v.flag = ?5) AND (NOT ?6 OR v.flag != 2)
               AND (?7 IS NULL OR v.color_label = ?7)
               AND (?8 IS NULL OR substr(e.capture_date,1,length(?8)) = ?8)
               {people}
               AND (?9 IS NULL OR e.camera = ?9) AND (?10 IS NULL OR e.lens = ?10)
               AND (?17 IS NULL OR e.aperture = ?17) AND (?18 IS NULL OR e.exposure_time = ?18)
               AND (?19 IS NULL OR e.iso = ?19) AND (?20 IS NULL OR e.focal_length = ?20)
               AND (?11 = '' OR instr(a.filename_folded, ?11) > 0 OR instr(e.capture_date, ?11) > 0
                            OR instr(lower(e.camera), ?11) > 0 OR instr(lower(e.lens), ?11) > 0
                            OR instr(lower(d.title), ?11) > 0 OR instr(lower(d.author), ?11) > 0
                            OR instr(lower(d.copyright), ?11) > 0 OR instr(lower(d.comment), ?11) > 0
                            OR EXISTS (SELECT 1 FROM assigned_tag t WHERE t.variant_id = v.id
                                       AND t.accepted = 1 AND instr(t.canonical, ?11) > 0)
                            OR (?12 IS NOT NULL AND v.id IN (
                                SELECT rowid FROM variant_text WHERE variant_text MATCH ?12)))
             ORDER BY m.position, a.filename_folded, a.filename, v.copy_number, v.id
             LIMIT ?13 OFFSET ?14",
        ))?;
        let rows = statement.query_map(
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
                (!text.is_empty()).then_some(&text),
                limit + 1,
                offset,
                local.as_ref().map(|location| &location.root),
                local.as_ref().map(|location| &location.relative),
                filter.exif.aperture,
                filter.exif.exposure_time,
                filter.exif.iso,
                filter.exif.focal_length,
                filter.variant,
            ],
            |row| {
                Ok((
                    MetadataHit {
                        version: RecipeVersion {
                            variant: row.get(0)?,
                            revision: row.get(12)?,
                        },
                        copy: row.get(1)?,
                        folder: row.get(2)?,
                        relative: row.get(3)?,
                        available: row.get(4)?,
                        exif: PhotoExif::from_row(row, 5)?,
                        saved: row.get(13)?,
                        recipe: None,
                        error: row.get(15)?,
                    },
                    row.get::<_, String>(14)?,
                ))
            },
        )?;
        let mut items = Vec::with_capacity(limit as usize);
        let mut next_offset = None;
        for row in rows {
            if items.len() == limit as usize {
                next_offset = offset.checked_add(limit);
                break;
            }
            let (mut item, recipe) = row?;
            if item.error.is_none() {
                item.recipe = Some(from_compose(recipe.as_bytes())?.into());
            }
            items.push(item);
        }
        Ok(MetadataPage { items, next_offset })
    }
}

pub(super) fn refresh_text_variant(conn: &Connection, variant: i64) -> Result<()> {
    conn.execute(
        "INSERT OR REPLACE INTO variant_text(rowid, filename, tags, camera, lens, capture_date)
         SELECT id, filename, tags, camera, lens, capture_date FROM variant_search_text WHERE id = ?1",
        [variant],
    )?;
    Ok(())
}

pub(super) fn refresh_text_asset(conn: &Connection, asset: i64) -> Result<()> {
    conn.execute(
        "INSERT OR REPLACE INTO variant_text(rowid, filename, tags, camera, lens, capture_date)
         SELECT id, filename, tags, camera, lens, capture_date FROM variant_search_text WHERE asset_id = ?1",
        [asset],
    )?;
    Ok(())
}
