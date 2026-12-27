use std::{
    ffi::{CString, c_char, c_int},
    fs,
    path::Path,
    ptr,
    sync::{Mutex, MutexGuard},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::raw::{ffi_result, ffi_string};

mod albums;
mod backup;
mod conflicts;
mod description;
mod exif;
mod folder;
mod imported_photo;
mod inventory;
mod migration;
mod people;
mod recipes;
mod roots;
mod semantic_index;
mod text_search;

const APPLICATION_ID: i64 = 0x5252_4157;
const SCHEMA_VERSION: i64 = 9;
const MINIMUM_WAL_SQLITE: i32 = 3_051_003;
const PLATFORM: &str = if cfg!(windows) { "windows" } else { "linux" };
const SCHEMA: &str = include_str!("schema.sql");
const V2: &str = include_str!("schema_v2.sql");
const V3: &str = include_str!("schema_v3.sql");
const V4: &str = include_str!("schema_v4.sql");
const V5: &str = include_str!("schema_v5.sql");
const V6: &str = include_str!("schema_v6.sql");
const V7: &str = include_str!("schema_v7.sql");
const V8: &str = include_str!("schema_v8.sql");
const V9: &str = include_str!("schema_v9.sql");

fn create_private_directory(path: &Path, recursive: bool) -> std::io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.recursive(recursive).create(path)
}

pub(crate) struct Catalog {
    connection: Mutex<Connection>,
    installation: String,
    people: Mutex<people::Index>,
}

#[derive(Serialize)]
struct Info {
    id: String,
    schema: i64,
    sqlite: &'static str,
    journal_mode: String,
    foreign_keys: bool,
}

#[derive(Serialize)]
struct Root {
    id: String,
    label: String,
    phase: String,
    path: Option<String>,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Request {
    Info,
    Roots,
    Albums,
    People {
        action: people::Action,
    },
    CreateAlbum {
        name: String,
    },
    RenameAlbum {
        album: i64,
        name: String,
    },
    DeleteAlbum {
        album: i64,
    },
    ChangeAlbum {
        album: i64,
        variants: Vec<i64>,
        add: bool,
    },
    ListMetadata {
        offset: u32,
        limit: u32,
        #[serde(default)]
        filter: text_search::MetadataFilter,
    },
    PhotoDescription {
        variant: i64,
    },
    UpdatePhotoDescription {
        variants: Vec<i64>,
        fields: description::PhotoDescription,
    },
    PlanImport {
        path: String,
    },
    BeginImport {
        path: String,
        label: Option<String>,
    },
    ImportBatch {
        root: String,
        limit: usize,
    },
    RetryImport {
        root: String,
    },
    ImportStatus {
        root: String,
    },
    ActivateRoot {
        root: String,
    },
    LoadRecipe {
        path: String,
        copy: u32,
    },
    SaveRecipe {
        path: String,
        copy: u32,
        expected: Option<recipes::RecipeVersion>,
        recipe: recipes::RecipeData,
    },
    CreateCopy {
        path: String,
        source_copy: u32,
        expected: Option<recipes::RecipeVersion>,
        recipe: recipes::RecipeData,
    },
    RemoveCopy {
        path: String,
        copy: u32,
        expected: Option<recipes::RecipeVersion>,
    },
    TrashPhoto {
        path: String,
        expected: Option<recipes::RecipeVersion>,
    },
    ListFolder {
        path: String,
        offset: u32,
        limit: u32,
        #[serde(default)]
        filter: folder::FolderFilter,
    },
    ReconcileFolder {
        path: String,
    },
    ExifChoices,
    BackfillExif {
        after: i64,
    },
    RelinkRoot {
        root: String,
        path: String,
        #[serde(default)]
        allow_missing: bool,
    },
    Backup {
        destination: String,
        lut_directory: String,
    },
}

impl Catalog {
    fn open(path: &Path, installation: String) -> Result<Self> {
        ensure!(
            !installation.is_empty()
                && installation.len() <= 80
                && installation
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-'),
            "Invalid catalogue installation identifier."
        );
        ensure!(
            rusqlite::version_number() >= MINIMUM_WAL_SQLITE,
            "The embedded SQLite version must be at least 3.51.3."
        );
        if let Some(directory) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
            fs::create_dir_all(directory).context("Could not create the catalogue directory.")?;
        }
        let mut connection =
            Connection::open(path).context("Could not open the photo catalogue.")?;
        connection.busy_timeout(Duration::from_secs(5))?;
        connection.pragma_update(None, "foreign_keys", true)?;
        connection.pragma_update(None, "trusted_schema", false)?;
        prepare_schema(&mut connection)?;
        let mode: String = connection.query_row("PRAGMA journal_mode=WAL", [], |row| row.get(0))?;
        ensure!(
            mode == "wal",
            "Could not enable WAL for the photo catalogue."
        );
        connection.pragma_update(None, "synchronous", "FULL")?;
        Ok(Self {
            connection: Mutex::new(connection),
            installation,
            people: Mutex::default(),
        })
    }

    fn connection(&self) -> Result<MutexGuard<'_, Connection>> {
        self.connection
            .lock()
            .map_err(|_| anyhow::anyhow!("The photo catalogue connection is unavailable."))
    }

    fn info(&self) -> Result<Info> {
        let conn = self.connection()?;
        let id = conn.query_row("SELECT id FROM catalog_identity", [], |row| row.get(0))?;
        let schema = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
        let journal_mode = conn.pragma_query_value(None, "journal_mode", |row| row.get(0))?;
        let foreign_keys = conn.pragma_query_value(None, "foreign_keys", |row| row.get(0))?;
        Ok(Info {
            id,
            schema,
            sqlite: rusqlite::version(),
            journal_mode,
            foreign_keys,
        })
    }

    fn roots(&self) -> Result<Vec<Root>> {
        let conn = self.connection()?;
        let mut query = conn.prepare(
            "SELECT r.id, r.label, r.phase, b.path
             FROM library_root r LEFT JOIN root_binding b
                ON b.root_id = r.id AND b.installation = ?1 AND b.platform = ?2
             ORDER BY r.label, r.id",
        )?;
        let rows = query.query_map(params![self.installation, PLATFORM], |row| {
            Ok(Root {
                id: row.get(0)?,
                label: row.get(1)?,
                phase: row.get(2)?,
                path: row.get(3)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
            .map_err(Into::into)
    }

    fn request(&self, request: Request) -> Result<Value> {
        Ok(match request {
            Request::Info => serde_json::to_value(self.info()?)?,
            Request::Roots => serde_json::to_value(self.roots()?)?,
            Request::Albums => serde_json::to_value(self.albums()?)?,
            Request::People { action } => self.people(action)?,
            Request::CreateAlbum { name } => serde_json::to_value(self.create_album(&name)?)?,
            Request::RenameAlbum { album, name } => {
                self.rename_album(album, &name)?;
                Value::Null
            }
            Request::DeleteAlbum { album } => {
                self.delete_album(album)?;
                Value::Null
            }
            Request::ChangeAlbum {
                album,
                variants,
                add,
            } => serde_json::to_value(self.change_album(album, variants, add)?)?,
            Request::ListMetadata {
                offset,
                limit,
                filter,
            } => serde_json::to_value(self.list_metadata(offset, limit, filter)?)?,
            Request::PhotoDescription { variant } => {
                serde_json::to_value(self.photo_description(variant)?)?
            }
            Request::UpdatePhotoDescription { variants, fields } => {
                serde_json::to_value(self.update_photo_description(variants, fields)?)?
            }
            Request::PlanImport { path } => {
                serde_json::to_value(inventory::scan(Path::new(&path))?.plan())?
            }
            Request::BeginImport { path, label } => {
                serde_json::to_value(self.begin_import(Path::new(&path), label.as_deref())?)?
            }
            Request::ImportBatch { root, limit } => {
                serde_json::to_value(self.import_batch(&root, limit)?)?
            }
            Request::RetryImport { root } => serde_json::to_value(self.retry_import(&root)?)?,
            Request::ImportStatus { root } => serde_json::to_value(self.import_status(&root)?)?,
            Request::ActivateRoot { root } => serde_json::to_value(self.activate_root(&root)?)?,
            Request::LoadRecipe { path, copy } => {
                serde_json::to_value(self.load_recipe(Path::new(&path), copy)?)?
            }
            Request::SaveRecipe {
                path,
                copy,
                expected,
                recipe,
            } => {
                serde_json::to_value(self.save_recipe(Path::new(&path), copy, expected, recipe)?)?
            }
            Request::CreateCopy {
                path,
                source_copy,
                expected,
                recipe,
            } => serde_json::to_value(self.create_copy(
                Path::new(&path),
                source_copy,
                expected,
                recipe,
            )?)?,
            Request::RemoveCopy {
                path,
                copy,
                expected,
            } => serde_json::to_value(self.remove_copy(Path::new(&path), copy, expected)?)?,
            Request::TrashPhoto { path, expected } => {
                serde_json::to_value(self.trash_photo(Path::new(&path), expected)?)?
            }
            Request::ListFolder {
                path,
                offset,
                limit,
                filter,
            } => {
                serde_json::to_value(self.list_folder(Path::new(&path), offset, limit, filter)?)?
            }
            Request::ReconcileFolder { path } => {
                serde_json::to_value(self.reconcile_folder(Path::new(&path))?)?
            }
            Request::ExifChoices => serde_json::to_value(self.exif_choices()?)?,
            Request::BackfillExif { after } => serde_json::to_value(self.backfill_exif(after)?)?,
            Request::RelinkRoot {
                root,
                path,
                allow_missing,
            } => serde_json::to_value(self.relink_root(&root, Path::new(&path), allow_missing)?)?,
            Request::Backup {
                destination,
                lut_directory,
            } => serde_json::to_value(
                self.backup(Path::new(&destination), Path::new(&lut_directory))?,
            )?,
        })
    }
}

fn prepare_schema(connection: &mut Connection) -> Result<()> {
    let transaction = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let current: i64 = transaction.pragma_query_value(None, "user_version", |row| row.get(0))?;
    let app: i64 = transaction.pragma_query_value(None, "application_id", |row| row.get(0))?;
    ensure!(
        (app == APPLICATION_ID && (1..=SCHEMA_VERSION).contains(&current))
            || (current == 0 && app == 0),
        "This database is not a supported RapidRAW catalogue."
    );
    if current == SCHEMA_VERSION {
        transaction.commit()?;
        return Ok(());
    }
    if current == 0 {
        let contents: bool = transaction.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%')",
            [],
            |row| row.get(0),
        )?;
        ensure!(
            !contents,
            "The database already contains data from another application."
        );
        transaction.execute_batch(SCHEMA)?;
        transaction.pragma_update(None, "application_id", APPLICATION_ID)?;
    }
    if current < 2 {
        transaction.execute_batch(V2)?;
        let mut scan = transaction.prepare("SELECT id, filename FROM asset")?;
        let mut update =
            transaction.prepare("UPDATE asset SET filename_folded = ?2 WHERE id = ?1")?;
        let rows = scan.query_map([], |row| {
            Ok((row.get::<_, i64>(0)?, row.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (id, filename) = row?;
            update.execute(params![id, filename.to_lowercase()])?;
        }
    }
    if current < 3 {
        transaction.execute_batch(V3)?;
    }
    if current < 4 {
        transaction.execute_batch(V4)?;
    }
    if current < 5 {
        transaction.execute_batch(V5)?;
    }
    if current < 6 {
        transaction.execute_batch(V6)?;
    }
    if current < 7 {
        transaction.execute_batch(V7)?;
    }
    if current < 8 {
        transaction.execute_batch(V8)?;
    }
    if current < 9 {
        transaction.execute_batch(V9)?;
    }
    transaction.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    transaction.commit()?;
    Ok(())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_open(
    path: *const c_char,
    installation: *const c_char,
) -> *mut Catalog {
    ffi_result(ptr::null_mut(), || {
        let path = Path::new(unsafe { ffi_string(path)? });
        let installation = unsafe { ffi_string(installation)? }.to_owned();
        Ok(Box::into_raw(Box::new(Catalog::open(path, installation)?)))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_close(catalog: *mut Catalog) {
    if !catalog.is_null() {
        drop(unsafe { Box::from_raw(catalog) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_request(
    catalog: *const Catalog,
    request: *const c_char,
    out: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let catalog = unsafe { catalog.as_ref() }.context("The photo catalogue is unavailable.")?;
        let out = unsafe { out.as_mut() }.context("Missing catalogue result output.")?;
        let request = serde_json::from_str(unsafe { ffi_string(request)? })
            .context("Invalid catalogue request.")?;
        let reply = serde_json::to_vec(&catalog.request(request)?)?;
        *out = CString::new(reply)?.into_raw();
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_free_result(value: *mut c_char) {
    if !value.is_null() {
        drop(unsafe { CString::from_raw(value) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn catalog_restore_backup(
    source: *const c_char,
    destination: *const c_char,
    out: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let source = Path::new(unsafe { ffi_string(source)? });
        let destination = Path::new(unsafe { ffi_string(destination)? });
        let out = unsafe { out.as_mut() }.context("Missing catalogue result output.")?;
        let reply = serde_json::to_vec(&backup::restore(source, destination)?)?;
        *out = CString::new(reply)?.into_raw();
        Ok(0)
    })
}
