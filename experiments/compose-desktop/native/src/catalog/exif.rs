use std::{
    fs::File,
    io::BufReader,
    panic::{AssertUnwindSafe, catch_unwind},
    path::Path,
};

use anyhow::{Result, ensure};
use chrono::NaiveDate;
use little_exif::{exif_tag::ExifTag, metadata::Metadata};
use rawler::formats::{
    bmff::Bmff,
    tiff::{IFD, Value, reader::TiffReader},
};
use rusqlite::{Row, Transaction, TransactionBehavior, params};
use serde::{Deserialize, Serialize};

use super::{Catalog, PLATFORM, imported_photo};

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub(super) struct PhotoExif {
    pub capture_date: Option<String>,
    pub camera: Option<String>,
    pub lens: Option<String>,
    pub aperture: Option<f64>,
    pub exposure_time: Option<f64>,
    pub iso: Option<u32>,
    pub focal_length: Option<f64>,
}

pub(super) type ExifFilter = PhotoExif;

#[derive(Serialize)]
pub(super) struct ExifChoices {
    dates: Vec<String>,
    cameras: Vec<String>,
    lenses: Vec<String>,
    apertures: Vec<f64>,
    exposure_times: Vec<f64>,
    iso_values: Vec<u32>,
    focal_lengths: Vec<f64>,
}

impl Catalog {
    pub(super) fn exif_choices(&self) -> Result<ExifChoices> {
        let conn = self.connection()?;
        fn read<T: rusqlite::types::FromSql>(
            conn: &rusqlite::Connection,
            installation: &str,
            column: &str,
        ) -> Result<Vec<T>> {
            let sql = format!(
                "SELECT DISTINCT e.{column} FROM asset_exif e
                 JOIN asset a ON a.id = e.asset_id
                 JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
                 JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
                 JOIN root_binding b ON b.root_id = a.root_id AND b.installation = ?1 AND b.platform = ?2
                 WHERE e.{column} IS NOT NULL ORDER BY e.{column}"
            );
            let mut query = conn.prepare(&sql)?;
            let values = query.query_map(params![installation, PLATFORM], |row| row.get(0))?;
            Ok(values.collect::<rusqlite::Result<_>>()?)
        }
        Ok(ExifChoices {
            dates: read(&conn, &self.installation, "capture_date")?,
            cameras: read(&conn, &self.installation, "camera")?,
            lenses: read(&conn, &self.installation, "lens")?,
            apertures: read(&conn, &self.installation, "aperture")?,
            exposure_times: read(&conn, &self.installation, "exposure_time")?,
            iso_values: read(&conn, &self.installation, "iso")?,
            focal_lengths: read(&conn, &self.installation, "focal_length")?,
        })
    }

    /// Upgrade old catalogues incrementally. Missing originals remain eligible on a later pass.
    pub(super) fn backfill_exif(&self, after: i64) -> Result<Option<i64>> {
        let candidates = {
            let conn = self.connection()?;
            let mut stmt = conn.prepare(
                "SELECT a.id, b.canonical_path, a.relative_path, a.bytes, a.fingerprint,
                        CASE WHEN o.asset_id IS NULL THEN a.modified_ns ELSE o.modified_ns END
                 FROM asset a
                 JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
                 JOIN root_binding b ON b.root_id = a.root_id AND b.installation = ?1 AND b.platform = ?2
                 LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
                 WHERE a.id > ?3 AND COALESCE(o.available, a.available) = 1
                   AND NOT EXISTS (SELECT 1 FROM asset_exif e WHERE e.asset_id = a.id AND e.capture_values_read = 1)
                 ORDER BY a.id LIMIT 24",
            )?;
            stmt.query_map(params![self.installation, PLATFORM, after], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, Vec<u8>>(4)?,
                    row.get::<_, Option<i64>>(5)?,
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?
        };
        let next = candidates.last().map(|(asset, ..)| *asset);
        let mut found = Vec::new();
        for (asset, folder, relative, bytes, fingerprint, modified) in candidates {
            let root = Path::new(&folder);
            let stamp = (bytes, modified);
            if imported_photo::stamp(root, &relative).ok() == Some(stamp)
                && let Ok(exif) = imported_photo::read_exif(root, &relative)
                && imported_photo::stamp(root, &relative).ok() == Some(stamp)
            {
                found.push((asset, fingerprint, exif));
            }
        }
        if !found.is_empty() {
            let mut conn = self.connection()?;
            let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
            for (asset, fingerprint, exif) in found {
                store_matching(&tx, asset, &fingerprint, &exif)?;
            }
            tx.commit()?;
        }
        Ok(next)
    }
}

pub(super) fn store_matching(
    tx: &Transaction<'_>,
    asset: i64,
    fingerprint: &[u8],
    exif: &PhotoExif,
) -> Result<()> {
    let retained: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM asset WHERE id = ?1 AND fingerprint = ?2)",
        params![asset, fingerprint],
        |row| row.get(0),
    )?;
    if retained {
        exif.store(tx, asset)?;
    }
    Ok(())
}

impl PhotoExif {
    pub fn validate(&self) -> Result<()> {
        ensure!(
            self.capture_date
                .as_deref()
                .is_none_or(|date| match date.len() {
                    7 => NaiveDate::parse_from_str(&format!("{date}-01"), "%Y-%m-%d").is_ok(),
                    10 => NaiveDate::parse_from_str(date, "%Y-%m-%d").is_ok(),
                    _ => false,
                }),
            "Invalid capture date."
        );
        ensure!(
            [self.aperture, self.exposure_time, self.focal_length]
                .into_iter()
                .flatten()
                .all(|value| value.is_finite() && value > 0.0)
                && self.iso.is_none_or(|value| value > 0),
            "Invalid capture settings filter."
        );
        Ok(())
    }

    pub fn from_row(row: &Row<'_>, start: usize) -> rusqlite::Result<Self> {
        Ok(Self {
            capture_date: row.get(start)?,
            camera: row.get(start + 1)?,
            lens: row.get(start + 2)?,
            aperture: row.get(start + 3)?,
            exposure_time: row.get(start + 4)?,
            iso: row.get(start + 5)?,
            focal_length: row.get(start + 6)?,
        })
    }

    pub fn read(path: &Path) -> Self {
        // A malformed metadata block must not prevent a photograph from being catalogued.
        catch_unwind(AssertUnwindSafe(|| {
            if crate::export_metadata::is_cr3(path) {
                read_cr3(path)
            } else {
                read_raster(path)
            }
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    }

    pub fn store(&self, tx: &Transaction<'_>, asset: i64) -> Result<()> {
        let inserted = tx.execute(
            "INSERT INTO asset_exif(asset_id, capture_date, camera, lens,
                                    aperture, exposure_time, iso, focal_length, capture_values_read)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 1)
             ON CONFLICT(asset_id) DO UPDATE SET
               capture_date = COALESCE(excluded.capture_date, asset_exif.capture_date),
               camera = COALESCE(excluded.camera, asset_exif.camera),
               lens = COALESCE(excluded.lens, asset_exif.lens),
               aperture = excluded.aperture, exposure_time = excluded.exposure_time,
               iso = excluded.iso, focal_length = excluded.focal_length, capture_values_read = 1
             WHERE asset_exif.capture_values_read = 0",
            params![
                asset,
                self.capture_date,
                self.camera,
                self.lens,
                self.aperture,
                self.exposure_time,
                self.iso,
                self.focal_length
            ],
        )?;
        if inserted == 1 {
            super::text_search::refresh_text_asset(tx, asset)?;
        }
        Ok(())
    }
}

fn read_cr3(path: &Path) -> Option<PhotoExif> {
    // Read the indicated ASCII tags directly. Full Rawler metadata decoding also parses
    // unrelated TIFF values and currently panics for some otherwise valid Canon CR3s.
    let bmff = Bmff::new(BufReader::new(File::open(path).ok()?)).ok()?;
    let desc = bmff.filebox.moov.cr3desc?;
    let base = desc.cmt1.tiff.root_ifd();
    let exif = desc.cmt2.tiff.root_ifd();
    Some(PhotoExif {
        capture_date: date(cr3_text(exif, 0x9003)).or_else(|| date(cr3_text(exif, 0x9004))),
        camera: camera(cr3_text(base, 0x010f), cr3_text(base, 0x0110)),
        lens: clean(cr3_text(exif, 0xa434)),
        aperture: cr3_ratio(exif, 0x829d),
        exposure_time: cr3_ratio(exif, 0x829a),
        iso: cr3_iso(exif, 0x8833).or_else(|| cr3_iso(exif, 0x8827)),
        focal_length: cr3_ratio(exif, 0x920a),
    })
}

fn cr3_text(ifd: &IFD, tag: u16) -> Option<&str> {
    match &ifd.get_entry(tag)?.value {
        Value::Ascii(values) => values.strings().first().map(String::as_str),
        _ => None,
    }
}

fn ratio(numerator: u32, denominator: u32) -> Option<f64> {
    (numerator > 0 && denominator > 0).then(|| f64::from(numerator) / f64::from(denominator))
}

fn cr3_ratio(ifd: &IFD, tag: u16) -> Option<f64> {
    let Value::Rational(values) = &ifd.get_entry(tag)?.value else {
        return None;
    };
    let value = values.first()?;
    ratio(value.n, value.d)
}

fn cr3_iso(ifd: &IFD, tag: u16) -> Option<u32> {
    match &ifd.get_entry(tag)?.value {
        Value::Short(values) => values
            .first()
            .copied()
            .map(u32::from)
            .filter(|&value| value != 0xffff),
        Value::Long(values) => values.first().copied(),
        _ => None,
    }
    .filter(|&value| value > 0)
}

fn read_raster(path: &Path) -> Option<PhotoExif> {
    let metadata = Metadata::new_from_path(path).ok()?;
    let text = |key| {
        metadata
            .get_tag_by_hex(key, None)
            .find_map(|tag| match tag {
                ExifTag::DateTimeOriginal(text)
                | ExifTag::CreateDate(text)
                | ExifTag::Make(text)
                | ExifTag::Model(text)
                | ExifTag::LensModel(text) => Some(text.as_str()),
                _ => None,
            })
    };
    let number = |tag| {
        metadata
            .get_tag_by_hex(tag, None)
            .find_map(|tag| match tag {
                ExifTag::FNumber(values)
                | ExifTag::ExposureTime(values)
                | ExifTag::FocalLength(values) => values
                    .first()
                    .and_then(|value| ratio(value.nominator, value.denominator)),
                _ => None,
            })
    };
    let iso = |tag| {
        metadata
            .get_tag_by_hex(tag, None)
            .find_map(|tag| match tag {
                ExifTag::ISOSpeed(values) => values.first().copied().filter(|&value| value > 0),
                ExifTag::ISO(values) => values
                    .first()
                    .copied()
                    .filter(|&value| value > 0 && value != 0xffff)
                    .map(u32::from),
                _ => None,
            })
    };
    Some(PhotoExif {
        capture_date: date(text(0x9003)).or_else(|| date(text(0x9004))),
        camera: camera(text(0x010f), text(0x0110)),
        lens: clean(text(0xa434)),
        aperture: number(0x829d),
        exposure_time: number(0x829a),
        iso: iso(0x8833).or_else(|| iso(0x8827)),
        focal_length: number(0x920a),
    })
}

fn date(value: Option<&str>) -> Option<String> {
    let raw = value?.trim().get(..10)?;
    NaiveDate::parse_from_str(raw, "%Y:%m:%d")
        .ok()
        .map(|date| date.format("%Y-%m-%d").to_string())
}

fn camera(make: Option<&str>, model: Option<&str>) -> Option<String> {
    match (clean(make), clean(model)) {
        (Some(make), Some(model))
            if !model
                .to_lowercase()
                .starts_with(&format!("{} ", make.to_lowercase()))
                && !model.eq_ignore_ascii_case(&make) =>
        {
            Some(format!("{make} {model}"))
        }
        (_, Some(model)) => Some(model),
        (make, None) => make,
    }
}

fn clean(value: Option<&str>) -> Option<String> {
    let value = value?.trim_matches(|c: char| c == '\0' || c.is_whitespace());
    (!value.is_empty() && value.len() <= 256 && !value.chars().any(char::is_control))
        .then(|| value.to_owned())
}
