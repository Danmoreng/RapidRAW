use std::{
    cmp::Ordering,
    collections::BinaryHeap,
    ffi::{CString, c_char, c_int},
    fs::{File, TryLockError},
    path::{Path, PathBuf},
    sync::Mutex,
};

use anyhow::{Context, Result, anyhow, ensure};
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{
    raw::{ffi_result, ffi_string},
    semantic::{DIMENSIONS, Embedding, MODEL_MANIFEST, PROFILE, SemanticModel, validate_embedding},
};

use super::{
    Catalog, PLATFORM,
    imported_photo::{identify, stamp},
    inventory::resolve_relative,
};

const PREVIEW_POLICY: &str = "oriented-srgb-raster-and-rapidraw-default-vulkan-1280-v2";

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Request {
    Status,
    Prepare,
    IndexOne,
    RetryFailures,
    Text {
        query: String,
        #[serde(default)]
        filter: SearchFilter,
    },
    Similar {
        path: String,
        #[serde(default)]
        filter: SearchFilter,
    },
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct SearchFilter {
    folder: Option<String>,
    album: Option<i64>,
    people: Vec<i64>,
    confirmed_only: bool,
    minimum_rating: u8,
    flag: Option<u8>,
    hide_rejected: bool,
    color_label: Option<u8>,
    limit: Option<u32>,
    #[serde(flatten)]
    exif: super::exif::ExifFilter,
}

#[derive(Serialize)]
struct Status {
    profile: &'static str,
    indexed: i64,
    pending: i64,
    failed: i64,
    unavailable: i64,
    failure: Option<String>,
}

#[derive(Serialize)]
struct Step {
    advanced: bool,
    busy: bool,
    status: Status,
}

struct Job {
    asset: i64,
    generation: i64,
    root: String,
    directory: PathBuf,
    relative: String,
    fingerprint: Vec<u8>,
}

#[derive(Serialize)]
struct SearchHit {
    pub asset: i64,
    pub variant: i64,
    pub copy: u32,
    folder: String,
    relative: String,
    pub similarity: f32,
}

// BinaryHeap keeps the least useful result at the top.
impl Ord for SearchHit {
    fn cmp(&self, other: &Self) -> Ordering {
        other
            .similarity
            .total_cmp(&self.similarity)
            .then(self.variant.cmp(&other.variant))
    }
}

impl PartialOrd for SearchHit {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

impl PartialEq for SearchHit {
    fn eq(&self, other: &Self) -> bool {
        self.cmp(other) == Ordering::Equal
    }
}

impl Eq for SearchHit {}

impl Catalog {
    fn semantic_status(&self) -> Result<Status> {
        let conn = self.connection()?;
        let mut statement = conn.prepare(
            "WITH local AS (
               SELECT a.relative_path, COALESCE(o.available, a.available) AS available, j.state, j.error
               FROM asset a JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
               JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
               JOIN root_binding b ON b.root_id = r.id AND b.installation = ?1 AND b.platform = ?2
               LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
               LEFT JOIN embedding_job j ON j.asset_id = a.id AND j.profile_id = ?3 AND j.fingerprint = a.fingerprint
             )
             SELECT count(*) FILTER (WHERE available = 1 AND state = 'indexed'),
                    count(*) FILTER (WHERE available = 1 AND (state IS NULL OR state IN ('pending', 'running'))),
                    count(*) FILTER (WHERE available = 1 AND state = 'failed'),
                    count(*) FILTER (WHERE available = 0),
                    (SELECT relative_path || ' — ' || error FROM local WHERE available = 1 AND state = 'failed' LIMIT 1)
             FROM local",
        )?;
        Ok(
            statement.query_row(params![self.installation, PLATFORM, PROFILE], |row| {
                Ok(Status {
                    profile: PROFILE,
                    indexed: row.get(0)?,
                    pending: row.get(1)?,
                    failed: row.get(2)?,
                    unavailable: row.get(3)?,
                    failure: row.get(4)?,
                })
            })?,
        )
    }

    fn prepare_semantic_jobs(&self) -> Result<Status> {
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute(
            "INSERT OR IGNORE INTO embedding_profile VALUES (?1, ?2, ?3, ?4)",
            params![PROFILE, MODEL_MANIFEST, PREVIEW_POLICY, DIMENSIONS as u32],
        )?;
        tx.execute(
            "INSERT INTO embedding_job(asset_id, profile_id, fingerprint, state)
             SELECT a.id, ?3, a.fingerprint, 'pending'
             FROM asset a JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
             JOIN root_binding b ON b.root_id = r.id AND b.installation = ?1 AND b.platform = ?2
             LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
             WHERE COALESCE(o.available, a.available) = 1
             ON CONFLICT(asset_id, profile_id) DO UPDATE SET fingerprint = excluded.fingerprint,
               state = 'pending', vector = NULL, error = NULL, updated_at = unixepoch()
             WHERE embedding_job.fingerprint != excluded.fingerprint",
            params![self.installation, PLATFORM, PROFILE],
        )?;
        tx.commit()?;
        drop(conn);
        self.semantic_status()
    }

    fn claim_semantic_job(&self) -> Result<Option<Job>> {
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        // The catalogue's filesystem lock excludes a second live indexer.
        tx.execute(
            "UPDATE embedding_job SET state = 'pending', updated_at = unixepoch()
             WHERE profile_id = ?1 AND state = 'running'",
            [PROFILE],
        )?;
        let job = tx.query_row(
            "SELECT a.id, j.generation + 1, a.root_id, b.canonical_path, a.relative_path, a.fingerprint
             FROM embedding_job j JOIN asset a ON a.id = j.asset_id AND a.fingerprint = j.fingerprint
             JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
             JOIN root_binding b ON b.root_id = r.id AND b.installation = ?1 AND b.platform = ?2
             LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
             WHERE j.profile_id = ?3 AND j.state = 'pending' AND COALESCE(o.available, a.available) = 1
             ORDER BY a.id LIMIT 1",
            params![self.installation, PLATFORM, PROFILE],
            |row| Ok(Job { asset: row.get(0)?, generation: row.get(1)?, root: row.get(2)?,
                directory: PathBuf::from(row.get::<_, String>(3)?), relative: row.get(4)?,
                fingerprint: row.get(5)? }),
        ).optional()?;
        if let Some(job) = &job {
            tx.execute(
                "UPDATE embedding_job SET state = 'running', generation = ?3, error = NULL, updated_at = unixepoch()
                 WHERE asset_id = ?1 AND profile_id = ?2",
                params![job.asset, PROFILE, job.generation],
            )?;
        }
        tx.commit()?;
        Ok(job)
    }

    fn index_semantic_photo(&self, model: &Mutex<SemanticModel>) -> Result<Step> {
        let lock = self.semantic_lock()?;
        let acquired = match lock.try_lock() {
            Ok(()) => true,
            Err(TryLockError::WouldBlock) => false,
            Err(TryLockError::Error(error)) => {
                return Err(error).context("Could not lock the embedding index.");
            }
        };
        let job = if acquired {
            self.claim_semantic_job()?
        } else {
            None
        };
        let advanced = job.is_some();
        if let Some(job) = job {
            let result = embed_job(&job, model);
            self.finish_semantic_job(&job, result)?;
        }
        Ok(Step {
            advanced,
            busy: !acquired,
            status: self.semantic_status()?,
        })
    }

    fn semantic_lock(&self) -> Result<File> {
        let conn = self.connection()?;
        let path = Path::new(conn.path().context("No local catalogue file.")?);
        let path = path.with_extension("semantic.lock");
        Ok(File::options()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(path)?)
    }

    fn finish_semantic_job(&self, job: &Job, result: Result<Embedding>) -> Result<()> {
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let current: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM asset a JOIN root_binding b ON b.root_id = a.root_id
             LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = b.installation AND o.platform = b.platform
             WHERE a.id = ?1 AND a.fingerprint = ?2 AND a.root_id = ?3 AND a.relative_path = ?4
               AND b.installation = ?5 AND b.platform = ?6 AND b.canonical_path = ?7
               AND COALESCE(o.available, a.available) = 1)",
            params![job.asset, job.fingerprint, job.root, job.relative, self.installation, PLATFORM,
                job.directory.to_str().context("Invalid catalogue folder path.")?],
            |row| row.get(0),
        )?;
        let (state, vector, error) = match result {
            _ if !current => ("pending", None, None),
            Ok(vector) => ("indexed", Some(encode(&vector)), None),
            Err(error) => ("failed", None, Some(error.to_string())),
        };
        tx.execute(
            "UPDATE embedding_job SET state = ?5, vector = ?6, error = ?7, updated_at = unixepoch()
             WHERE asset_id = ?1 AND profile_id = ?2 AND fingerprint = ?3 AND generation = ?4 AND state = 'running'",
            params![job.asset, PROFILE, job.fingerprint, job.generation, state, vector, error],
        )?;
        tx.commit()?;
        Ok(())
    }

    fn retry_semantic_failures(&self) -> Result<Status> {
        self.connection()?.execute(
            "UPDATE embedding_job SET state = 'pending', error = NULL, updated_at = unixepoch()
             WHERE profile_id = ?1 AND state = 'failed'",
            [PROFILE],
        )?;
        self.semantic_status()
    }

    fn similar_source(&self, path: &Path) -> Result<(i64, Embedding)> {
        let location = self
            .locate(path)?
            .filter(|location| location.is_ready())
            .context("Select a photo from a catalogued folder.")?;
        let conn = self.connection()?;
        let (id, bytes): (i64, Vec<u8>) = conn
            .query_row(
                "SELECT a.id, j.vector FROM asset a JOIN embedding_job j ON j.asset_id = a.id
             WHERE a.root_id = ?1 AND a.relative_path = ?2 AND j.profile_id = ?3
               AND j.fingerprint = a.fingerprint AND j.state = 'indexed'",
                params![location.root, location.relative, PROFILE],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?
            .context("Index this photo before searching for similar photos.")?;
        Ok((id, decode(&bytes)?))
    }

    fn semantic_search(
        &self,
        query: &Embedding,
        exclude: Option<i64>,
        filters: SearchFilter,
    ) -> Result<Vec<SearchHit>> {
        let limit = filters.limit.unwrap_or(80) as usize;
        ensure!(
            (1..=200).contains(&limit)
                && filters.minimum_rating <= 5
                && filters.flag.is_none_or(|flag| flag <= 2)
                && filters.color_label.is_none_or(|label| label <= 5),
            "Invalid photo search filters."
        );
        filters.exif.validate()?;
        let local = if let Some(path) = &filters.folder {
            Some(
                self.locate(Path::new(path))?
                    .filter(|location| location.is_ready())
                    .context("This folder is outside the catalogue.")?,
            )
        } else {
            None
        };
        let conn = self.connection()?;
        if let Some(album) = filters.album {
            super::albums::require_album(&conn, album)?;
        }
        let people = super::people::filter(&filters.people, filters.confirmed_only);
        let mut statement = conn.prepare(&format!(
            "WITH match AS (
               SELECT a.id AS asset, v.id AS variant, v.copy_number, b.path, a.relative_path, j.vector,
                 row_number() OVER (PARTITION BY a.id ORDER BY v.copy_number, v.id) AS choice
               FROM variant v JOIN asset a ON a.id = v.asset_id
               JOIN variant original ON original.asset_id = a.id AND original.copy_number = 0 AND original.deleted_at IS NULL
               JOIN library_root r ON r.id = a.root_id AND r.phase = 'ready'
               JOIN root_binding b ON b.root_id = r.id AND b.installation = ?1 AND b.platform = ?2
               JOIN embedding_job j ON j.asset_id = a.id AND j.profile_id = ?3
                 AND j.state = 'indexed' AND j.fingerprint = a.fingerprint
               LEFT JOIN asset_observation o ON o.asset_id = a.id AND o.installation = ?1 AND o.platform = ?2
               LEFT JOIN asset_exif e ON e.asset_id = a.id
               LEFT JOIN album_member m ON m.album_id = ?14 AND m.variant_id = v.id
               WHERE v.deleted_at IS NULL AND v.render_error IS NULL AND COALESCE(o.available, a.available) = 1
                 AND v.rating >= ?4 AND (?5 IS NULL OR v.flag = ?5) AND (NOT ?6 OR v.flag != 2)
                 AND (?7 IS NULL OR v.color_label = ?7) AND (?8 IS NULL OR a.id != ?8)
                 AND (?9 IS NULL OR (a.root_id = ?9 AND a.parent_path = ?10))
                 AND (?11 IS NULL OR substr(e.capture_date,1,length(?11)) = ?11)
                 {people}
                 AND (?12 IS NULL OR e.camera = ?12) AND (?13 IS NULL OR e.lens = ?13)
                 AND (?14 IS NULL OR m.album_id IS NOT NULL)
                 AND (?15 IS NULL OR e.aperture = ?15) AND (?16 IS NULL OR e.exposure_time = ?16)
                 AND (?17 IS NULL OR e.iso = ?17) AND (?18 IS NULL OR e.focal_length = ?18)
                 AND (?14 IS NOT NULL OR a.kind != 'jpeg' OR v.copy_number > 0 OR v.saved_recipe = 1 OR v.rating > 0
                   OR v.flag > 0 OR v.color_label > 0
                   OR EXISTS(SELECT 1 FROM assigned_tag t WHERE t.variant_id = v.id AND t.accepted = 1)
                   OR NOT EXISTS (
                     SELECT 1 FROM asset raw
                     JOIN variant source ON source.asset_id = raw.id AND source.copy_number = 0 AND source.deleted_at IS NULL
                     WHERE raw.root_id = a.root_id AND raw.parent_path = a.parent_path
                       AND raw.kind = 'cr3' AND substr(raw.filename, 1, length(raw.filename) - 4) =
                         substr(a.filename, 1, length(a.filename) - CASE WHEN substr(a.filename_folded, -5) = '.jpeg' THEN 5 ELSE 4 END)
                   ))
             )
             SELECT asset, variant, copy_number, path, relative_path, vector FROM match WHERE choice = 1",
        ))?;
        let mut rows = statement.query(params![
            self.installation,
            PLATFORM,
            PROFILE,
            filters.minimum_rating,
            filters.flag,
            filters.hide_rejected,
            filters.color_label,
            exclude,
            local.as_ref().map(|path| &path.root),
            local.as_ref().map(|path| &path.relative),
            filters.exif.capture_date,
            filters.exif.camera,
            filters.exif.lens,
            filters.album,
            filters.exif.aperture,
            filters.exif.exposure_time,
            filters.exif.iso,
            filters.exif.focal_length,
        ])?;
        let mut results = BinaryHeap::<SearchHit>::with_capacity(limit);
        while let Some(row) = rows.next()? {
            let bytes = row.get_ref(5)?.as_blob()?;
            let vector = decode(bytes)?;
            let similarity = query
                .iter()
                .zip(vector)
                .map(|(&a, b)| f64::from(a) * f64::from(b))
                .sum::<f64>()
                .clamp(-1.0, 1.0) as f32;
            let variant: i64 = row.get(1)?;
            if let Some(worst) = results.peek().filter(|_| results.len() == limit) {
                if similarity < worst.similarity
                    || (similarity == worst.similarity && variant >= worst.variant)
                {
                    continue;
                }
                results.pop();
            }
            results.push(SearchHit {
                asset: row.get(0)?,
                variant,
                copy: row.get(2)?,
                folder: row.get(3)?,
                relative: row.get(4)?,
                similarity,
            });
        }
        Ok(results.into_sorted_vec())
    }
}

fn embed_job(job: &Job, model: &Mutex<SemanticModel>) -> Result<Embedding> {
    let identity = identify(&job.directory, &job.relative)?;
    ensure!(
        identity.fingerprint.as_slice() == job.fingerprint,
        "The photo changed. Refresh the folder to verify it."
    );
    let path = resolve_relative(&job.directory, &job.relative)?;
    let vector = model
        .lock()
        .map_err(|_| anyhow!("The embedding model is unavailable."))?
        .embed_image(&path)?;
    ensure!(
        stamp(&job.directory, &job.relative)? == (identity.bytes, identity.modified_ns),
        "The photo changed while it was being indexed."
    );
    Ok(vector)
}

fn encode(vector: &Embedding) -> Vec<u8> {
    vector
        .iter()
        .flat_map(|value| value.to_le_bytes())
        .collect()
}

fn decode(bytes: &[u8]) -> Result<Embedding> {
    ensure!(
        bytes.len() == DIMENSIONS * 4,
        "The stored embedding has the wrong dimensions."
    );
    let mut vector = [0.0; DIMENSIONS];
    for (sample, bytes) in vector.iter_mut().zip(bytes.chunks_exact(4)) {
        *sample = f32::from_le_bytes(bytes.try_into()?);
    }
    validate_embedding(&vector)?;
    Ok(vector)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_semantic_request(
    catalog: *const Catalog,
    model: *const Mutex<SemanticModel>,
    request: *const c_char,
    out: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let catalog = unsafe { catalog.as_ref() }.context("The photo catalogue is unavailable.")?;
        let out = unsafe { out.as_mut() }.context("Missing search result output.")?;
        let request = serde_json::from_str(unsafe { ffi_string(request)? })?;
        let require_model =
            || unsafe { model.as_ref() }.context("The photo search model is unavailable.");
        let reply: Value = match request {
            Request::Status => serde_json::to_value(catalog.semantic_status()?)?,
            Request::Prepare => serde_json::to_value(catalog.prepare_semantic_jobs()?)?,
            Request::RetryFailures => serde_json::to_value(catalog.retry_semantic_failures()?)?,
            Request::IndexOne => {
                serde_json::to_value(catalog.index_semantic_photo(require_model()?)?)?
            }
            Request::Text { query, filter } => {
                let vector = require_model()?
                    .lock()
                    .map_err(|_| anyhow!("The embedding model is unavailable."))?
                    .embed_text(&query)?;
                serde_json::to_value(catalog.semantic_search(&vector, None, filter)?)?
            }
            Request::Similar { path, filter } => {
                let (asset, vector) = catalog.similar_source(Path::new(&path))?;
                serde_json::to_value(catalog.semantic_search(&vector, Some(asset), filter)?)?
            }
        };
        *out = CString::new(serde_json::to_vec(&reply)?)?.into_raw();
        Ok(0)
    })
}
