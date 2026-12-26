use std::{
    fs::{self, DirBuilder, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use rusqlite::{
    Connection, OpenFlags,
    backup::{Backup, StepResult},
};
use serde::{Deserialize, Serialize};

use crate::lut::{LutId, validate_archive};

use super::{APPLICATION_ID, Catalog, SCHEMA_VERSION};

const FORMAT: u32 = 1;
const DATABASE: &str = "catalog.sqlite3";
const MANIFEST: &str = "rapidraw-backup.json";
const LUTS: &str = "luts";
const MAX_MANIFEST_BYTES: u64 = 32 * 1024 * 1024;

#[derive(Serialize, Deserialize, PartialEq, Eq)]
struct FileRecord {
    bytes: u64,
    blake3: String,
}

#[derive(Serialize, Deserialize)]
struct LutRecord {
    id: LutId,
    file: FileRecord,
}

#[derive(Serialize, Deserialize)]
struct Manifest {
    format: u32,
    schema: i64,
    catalog: String,
    database: FileRecord,
    luts: Vec<LutRecord>,
}

#[derive(Serialize)]
pub(super) struct BackupResult {
    directory: PathBuf,
    catalog: String,
    luts: usize,
}

impl Catalog {
    pub(super) fn backup(&self, destination: &Path, luts: &Path) -> Result<BackupResult> {
        let source = self
            .connection()?
            .path()
            .context("The catalogue does not have a local database file.")?
            .to_owned();
        let mut source = read_only(Path::new(&source))?;
        let snapshot = source.transaction()?;
        let identity = read_identity(&snapshot)?;

        reserve_destination(destination)?;
        let database = destination.join(DATABASE);
        let mut copy = Connection::open(&database)?;
        copy.pragma_update(None, "synchronous", "FULL")?;
        {
            let backup = Backup::new(&snapshot, &mut copy)?;
            let mut last_progress = Instant::now();
            loop {
                match backup.step(256)? {
                    StepResult::Done => break,
                    StepResult::More => last_progress = Instant::now(),
                    _ => {
                        ensure!(
                            last_progress.elapsed() < Duration::from_secs(10),
                            "The catalogue was busy during backup. Try again."
                        );
                        thread::sleep(Duration::from_millis(25));
                    }
                }
            }
        }
        snapshot.commit()?;
        let mode: String = copy.query_row("PRAGMA journal_mode=DELETE", [], |row| row.get(0))?;
        ensure!(
            mode == "delete",
            "Could not finalize a standalone catalogue snapshot."
        );
        ensure!(
            read_identity(&copy)? == identity,
            "The snapshot catalogue identity changed."
        );
        validate_database(&copy)?;
        let assets = lut_ids(&copy)?;
        copy.close().map_err(|(_, error)| error)?;
        File::options().write(true).open(&database)?.sync_all()?;

        let target_luts = destination.join(LUTS);
        create_lut_directory(&target_luts, &assets)?;
        let mut records = Vec::with_capacity(assets.len());
        for id in assets {
            let file = target_luts.join(lut_filename(id));
            let source = luts.join(lut_filename(id));
            copy_file(&source, &file)
                .with_context(|| format!("Could not back up the saved LUT {id}."))?;
            validate_archive(&file, id)?;
            records.push(LutRecord {
                id,
                file: digest(&file)?,
            });
        }
        let manifest = Manifest {
            format: FORMAT,
            schema: identity.0,
            catalog: identity.1,
            database: digest(&database)?,
            luts: records,
        };
        finish(destination, manifest)
    }
}

pub(super) fn restore(source: &Path, destination: &Path) -> Result<BackupResult> {
    let mut data = Vec::new();
    open_regular(&source.join(MANIFEST))?
        .take(MAX_MANIFEST_BYTES + 1)
        .read_to_end(&mut data)?;
    ensure!(
        data.len() as u64 <= MAX_MANIFEST_BYTES,
        "The backup manifest is too large."
    );
    let manifest: Manifest = serde_json::from_slice(&data).context("Invalid backup manifest.")?;
    ensure!(
        manifest.format == FORMAT,
        "Unsupported catalogue backup format."
    );

    reserve_destination(destination)?;
    let database = destination.join(DATABASE);
    copy_file(&source.join(DATABASE), &database)?;
    ensure!(
        digest(&database)? == manifest.database,
        "The catalogue backup checksum does not match."
    );
    let verified = read_only(&database)?;
    let (schema, id) = read_identity(&verified)?;
    ensure!(
        schema == manifest.schema && id == manifest.catalog,
        "The backup catalogue identity does not match."
    );
    validate_database(&verified)?;
    let assets = lut_ids(&verified)?;
    ensure!(
        manifest
            .luts
            .iter()
            .map(|record| record.id)
            .eq(assets.iter().copied()),
        "The backup is missing required LUTs or lists unexpected LUTs."
    );
    drop(verified);
    let target_luts = destination.join(LUTS);
    create_lut_directory(&target_luts, &assets)?;
    for record in &manifest.luts {
        let id = record.id;
        let file = target_luts.join(lut_filename(id));
        copy_file(&source.join(LUTS).join(lut_filename(id)), &file)?;
        ensure!(
            digest(&file)? == record.file,
            "The backup checksum for LUT {id} does not match."
        );
        validate_archive(&file, id)?;
    }
    finish(destination, manifest)
}

fn read_only(path: &Path) -> Result<Connection> {
    ensure!(
        fs::symlink_metadata(path)?.is_file(),
        "Expected a regular catalogue database."
    );
    let connection = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    connection.busy_timeout(Duration::from_secs(5))?;
    connection.pragma_update(None, "foreign_keys", true)?;
    connection.pragma_update(None, "trusted_schema", false)?;
    Ok(connection)
}

fn read_identity(conn: &Connection) -> Result<(i64, String)> {
    let app: i64 = conn.pragma_query_value(None, "application_id", |row| row.get(0))?;
    let schema: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    ensure!(
        app == APPLICATION_ID && (1..=SCHEMA_VERSION).contains(&schema),
        "This backup does not contain a supported RapidRAW catalogue."
    );
    let id = conn.query_one("SELECT id FROM catalog_identity", [], |row| row.get(0))?;
    Ok((schema, id))
}

fn validate_database(conn: &Connection) -> Result<()> {
    let check: String = conn.query_row("PRAGMA integrity_check(1)", [], |row| row.get(0))?;
    ensure!(
        check == "ok",
        "The catalogue snapshot failed its integrity check: {check}"
    );
    let mut foreign_keys = conn.prepare("PRAGMA foreign_key_check")?;
    ensure!(
        foreign_keys.query([])?.next()?.is_none(),
        "The catalogue snapshot has missing references."
    );
    Ok(())
}

fn lut_ids(conn: &Connection) -> Result<Vec<LutId>> {
    let mut query = conn.prepare(
        "SELECT DISTINCT json_extract(recipe_json, '$.edit.lut.asset') AS lut
         FROM variant WHERE json_type(recipe_json, '$.edit.lut.asset') = 'text'
         ORDER BY lut",
    )?;
    query
        .query_map([], |row| row.get::<_, String>(0))?
        .map(|result| LutId::try_from(result?))
        .collect()
}

fn lut_filename(id: LutId) -> String {
    format!("{id}.rrlut")
}

fn reserve_destination(path: &Path) -> Result<()> {
    let builder = &mut DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder
        .create(path)
        .with_context(|| format!("Could not create a new backup location at {:?}.", path))
}

fn create_lut_directory(path: &Path, assets: &[LutId]) -> Result<()> {
    if !assets.is_empty() {
        fs::create_dir(path)?;
    }
    Ok(())
}

fn open_regular(path: &Path) -> Result<File> {
    ensure!(
        fs::symlink_metadata(path)?.is_file(),
        "Expected a regular file at {:?}.",
        path
    );
    Ok(File::open(path)?)
}

fn copy_file(source: &Path, destination: &Path) -> Result<()> {
    let mut source = open_regular(source)?;
    let mut file = File::create_new(destination)?;
    io::copy(&mut source, &mut file)?;
    file.sync_all()?;
    Ok(())
}

fn digest(path: &Path) -> Result<FileRecord> {
    let mut file = open_regular(path)?;
    let bytes = file.metadata()?.len();
    let mut hasher = blake3::Hasher::new();
    hasher.update_reader(&mut file)?;
    Ok(FileRecord {
        bytes,
        blake3: hasher.finalize().to_hex().to_string(),
    })
}

fn finish(directory: &Path, manifest: Manifest) -> Result<BackupResult> {
    let mut file = tempfile::NamedTempFile::new_in(directory)?;
    serde_json::to_writer_pretty(&mut file, &manifest)?;
    file.write_all(b"\n")?;
    file.as_file().sync_all()?;
    #[cfg(unix)]
    if !manifest.luts.is_empty() {
        File::open(directory.join(LUTS))?.sync_all()?;
    }
    // The manifest is the completion marker for both a backup and a verified restore.
    file.persist_noclobber(directory.join(MANIFEST))?;
    #[cfg(unix)]
    {
        File::open(directory)?.sync_all()?;
        let parent = directory
            .parent()
            .filter(|path| !path.as_os_str().is_empty());
        File::open(parent.unwrap_or(Path::new(".")))?.sync_all()?;
    }
    Ok(BackupResult {
        directory: directory.to_owned(),
        catalog: manifest.catalog,
        luts: manifest.luts.len(),
    })
}
