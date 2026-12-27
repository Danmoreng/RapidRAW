use std::{
    collections::{HashMap, HashSet},
    fs::{self, File},
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{
    Catalog, PLATFORM,
    imported_photo::{identify, stamp},
    inventory::resolve_relative,
};
use crate::people::{Face, Recognizer};
use learning::{References, vector};

mod learning;

const PREVIOUS_PROFILE: &str = "yunet-2023mar-sface-2021dec-v1";
const PROFILE: &str = "yunet-2023mar-sface-2021dec-v2";

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq, Eq, Hash)]
pub(super) struct Group {
    id: i64,
    cover: i64,
    count: i64,
}

#[derive(Deserialize, Serialize, PartialEq, Eq, Hash)]
pub(super) struct Duplicate {
    source: Group,
    target: Group,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub(super) enum Action {
    Open {
        directory: PathBuf,
        enable: bool,
    },
    Sync {
        retry: bool,
    },
    Status,
    Step {
        models: PathBuf,
        runtime: PathBuf,
        variant: Option<i64>,
    },
    Pause {
        paused: bool,
    },
    Recheck,
    Groups,
    Duplicates,
    Regroup {
        pairs: Vec<Duplicate>,
    },
    Review,
    Hidden,
    Members {
        person: i64,
    },
    Photo {
        variant: i64,
    },
    Suggestions {
        person: i64,
    },
    Thumbnail {
        face: i64,
    },
    Name {
        person: i64,
        name: String,
        face: i64,
    },
    Confirm {
        person: i64,
        faces: Vec<i64>,
    },
    Separate {
        person: i64,
        faces: Vec<i64>,
    },
    Hide {
        person: i64,
        faces: Vec<i64>,
    },
    Restore {
        faces: Vec<i64>,
    },
    Remove {
        person: i64,
        faces: Vec<i64>,
    },
    Merge {
        groups: Vec<Group>,
        name: String,
    },
    Move {
        face: i64,
        person: i64,
        into: i64,
    },
    Reject {
        person: i64,
        face: i64,
    },
    Clear,
}

#[derive(Default)]
pub(super) struct Index {
    database: Option<(PathBuf, File)>,
    recognizer: Option<Recognizer>,
    references: Option<References>,
}

struct Job {
    asset: i64,
    directory: PathBuf,
    relative: String,
    fingerprint: Vec<u8>,
}

impl Index {
    fn open(&mut self, conn: &Connection, directory: &Path, enable: bool) -> Result<bool> {
        if self.database.is_some() {
            return Ok(true);
        }
        let id: String = conn.query_row("SELECT id FROM catalog_identity", [], |row| row.get(0))?;
        let source = Path::new(conn.path().context("Missing catalogue path.")?).canonicalize()?;
        let key = blake3::hash(format!("{}:{}", id, source.to_string_lossy()).as_bytes()).to_hex();
        let path = directory.join(format!("{key}.sqlite3"));
        if !enable && !path.try_exists()? {
            return Ok(false);
        }
        super::create_private_directory(directory, true)?;
        let lock = File::options()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(path.with_extension("lock"))?;
        lock.try_lock()
            .context("People is already open for this catalogue in another window.")?;
        conn.execute(
            "ATTACH DATABASE ?1 AS people",
            [path.to_str().context("Invalid People directory.")?],
        )?;
        let init = (|| -> Result<()> {
            conn.execute_batch(
                "PRAGMA people.secure_delete=ON; PRAGMA people.journal_mode=DELETE;",
            )?;
            let tx = conn.unchecked_transaction()?;
            tx.execute_batch(include_str!("people.sql"))?;
            tx.execute(
                "INSERT INTO people.settings(profile) SELECT ?1 WHERE NOT EXISTS(SELECT 1 FROM people.settings)",
                [PROFILE],
            )?;
            let profile: String =
                tx.query_row("SELECT profile FROM people.settings", [], |r| r.get(0))?;
            if profile == PREVIOUS_PROFILE {
                tx.execute("UPDATE people.settings SET profile=?1", [PROFILE])?;
                learning::schedule(&tx)?;
            } else {
                ensure!(
                    profile == PROFILE,
                    "This people index was created by another model version."
                );
            }
            tx.commit()?;
            Ok(())
        })();
        if let Err(e) = init {
            conn.execute_batch("DETACH DATABASE people")?;
            return Err(e);
        }
        self.database = Some((path, lock));
        Ok(true)
    }

    fn release(&mut self) {
        self.recognizer = None;
        self.references = None;
    }

    fn clear(&mut self, conn: &Connection) -> Result<()> {
        self.release();
        let (path, _) = self.database.as_ref().context("People is disabled.")?;
        conn.execute_batch("DETACH DATABASE people")?;
        if let Err(error) = fs::remove_file(path) {
            conn.execute("ATTACH DATABASE ?1 AS people", [path.to_str().unwrap()])?;
            return Err(error).context("Could not remove the people index.");
        }
        self.database = None;
        Ok(())
    }

    fn next_job(catalog: &Catalog, variant: Option<i64>) -> Result<Option<Job>> {
        Ok(catalog.connection()?.query_row(
            "SELECT a.id,b.canonical_path,a.relative_path,a.fingerprint FROM people.scan s
             JOIN asset a ON a.id=s.asset AND a.fingerprint=s.fingerprint
             JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
             JOIN library_root r ON r.id=a.root_id AND r.phase='ready'
             JOIN root_binding b ON b.root_id=a.root_id AND b.installation=?1 AND b.platform=?2
             LEFT JOIN asset_observation o ON o.asset_id=a.id AND o.installation=?1 AND o.platform=?2
             WHERE s.state='pending' AND COALESCE(o.available,a.available)=1
               AND (?3 IS NULL OR s.asset=(SELECT asset_id FROM variant WHERE id=?3 AND deleted_at IS NULL))
               AND (SELECT paused FROM people.settings)=0 ORDER BY s.asset LIMIT 1",
            params![catalog.installation, PLATFORM, variant],
            |r| Ok(Job {
                asset: r.get(0)?,
                directory: PathBuf::from(r.get::<_, String>(1)?),
                relative: r.get(2)?,
                fingerprint: r.get(3)?,
            }),
        ).optional()?)
    }

    fn step(
        &mut self,
        catalog: &Catalog,
        models: &Path,
        runtime: &Path,
        variant: Option<i64>,
    ) -> Result<Value> {
        let mut job = Self::next_job(catalog, variant)?;
        if variant.is_some() && job.is_none() {
            job = Self::next_job(catalog, None)?;
        }
        let Some(job) = job else {
            self.release();
            return Ok(json!(false));
        };
        if self.recognizer.is_none() {
            self.recognizer = Some(Recognizer::open(models, runtime)?);
        }
        let analysis = job.analyze(self.recognizer.as_mut().unwrap());
        let mut conn = catalog.connection()?;
        if self.references.is_none() {
            self.references = Some(References::load(&conn, true)?);
        }
        let refs = self.references.as_mut().unwrap();
        let tx = conn.transaction()?;
        let current: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM asset a JOIN root_binding b ON b.root_id=a.root_id
             JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
             LEFT JOIN asset_observation o ON o.asset_id=a.id AND o.installation=?1 AND o.platform=?2
             WHERE b.installation=?1 AND b.platform=?2 AND a.id=?3 AND a.fingerprint=?4
               AND a.relative_path=?5 AND b.canonical_path=?6 AND COALESCE(o.available,a.available)=1)",
            params![catalog.installation, PLATFORM, job.asset, job.fingerprint, job.relative, job.directory.to_str()],
            |r| r.get(0),
        )?;
        if !current {
            return Ok(json!(true));
        }
        let mut additions = Vec::new();
        match analysis {
            Ok(faces) => {
                let mut used = HashSet::new();
                let mut candidates = Vec::new();
                for f in faces {
                    let best = if refs.is_object(|| learning::fingerprint(&f.thumbnail))? {
                        None
                    } else {
                        Some(refs.identify(&f.vector))
                    };
                    let matched = best
                        .as_ref()
                        .and_then(|m| m.confident().or_else(|| refs.cluster(&f.vector)))
                        .filter(|id| !used.contains(id));
                    let person = if let Some(id) = matched {
                        id
                    } else {
                        tx.execute("INSERT INTO people.person DEFAULT VALUES", [])?;
                        tx.last_insert_rowid()
                    };
                    let [x, y, w, h] = f.bounds;
                    let encoded: Vec<u8> =
                        f.vector.into_iter().flat_map(f32::to_le_bytes).collect();
                    tx.execute(
                        "INSERT INTO people.face(asset,person,x,y,width,height,vector)
                         VALUES(?1,?2,?3,?4,?5,?6,?7)",
                        params![job.asset, person, x, y, w, h, encoded],
                    )?;
                    let face = tx.last_insert_rowid();
                    tx.execute(
                        "INSERT INTO people.portrait(face,jpeg) VALUES(?1,?2)",
                        params![face, f.thumbnail],
                    )?;
                    if let Some(best) = best {
                        used.insert(person);
                        if matched.is_none() || best.confident().is_none() {
                            additions.push((person, f.vector));
                        }
                        if best.confident().is_none() {
                            candidates.push((face, best));
                        }
                    } else {
                        tx.execute(
                            "INSERT INTO people.visibility(face,decision) VALUES(?1,'automatic')",
                            [face],
                        )?;
                    }
                }
                for (face, best) in candidates {
                    best.review(&tx, face, None)?;
                }
                tx.execute(
                    "UPDATE people.scan SET state='done',error=NULL WHERE asset=?1",
                    [job.asset],
                )?;
            }
            Err(error) => {
                tx.execute(
                    "UPDATE people.scan SET state='failed',error=?2 WHERE asset=?1",
                    params![job.asset, error.to_string()],
                )?;
            }
        }
        tx.commit()?;
        for (person, face) in additions {
            refs.record(person, job.asset, face);
        }
        Ok(json!(true))
    }
}

impl Job {
    fn analyze(&self, recognizer: &mut Recognizer) -> Result<Vec<Face>> {
        let identity = identify(&self.directory, &self.relative)?;
        ensure!(
            identity.fingerprint.as_slice() == self.fingerprint,
            "The photo changed. Refresh its folder."
        );
        let path = resolve_relative(&self.directory, &self.relative)?;
        let faces = recognizer.analyze(&path)?;
        ensure!(
            stamp(&self.directory, &self.relative)? == (identity.bytes, identity.modified_ns),
            "The photo changed during face analysis."
        );
        Ok(faces)
    }
}

fn prune_groups(conn: &Connection) -> Result<()> {
    conn.execute(
        "DELETE FROM people.group_cover AS c WHERE NOT EXISTS(
           SELECT 1 FROM people.face f WHERE f.id=c.face AND f.person=c.person)",
        [],
    )?;
    conn.execute(
        "DELETE FROM people.person WHERE NOT EXISTS(
           SELECT 1 FROM people.face f WHERE f.person=people.person.id)",
        [],
    )?;
    Ok(())
}

fn sync(conn: &mut Connection, installation: &str, retry: bool) -> Result<()> {
    let tx = conn.transaction()?;
    let removed = tx.execute(
        "DELETE FROM people.scan WHERE NOT EXISTS(
           SELECT 1 FROM asset a JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
           WHERE a.id=people.scan.asset AND a.fingerprint=people.scan.fingerprint)",[])?;
    prune_groups(&tx)?;
    if removed > 0 {
        learning::schedule(&tx)?;
    }
    tx.execute(
        "INSERT OR IGNORE INTO people.scan(asset,fingerprint)
         SELECT a.id,a.fingerprint FROM asset a
         JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
         JOIN library_root r ON r.id=a.root_id AND r.phase='ready'
         JOIN root_binding b ON b.root_id=a.root_id AND b.installation=?1 AND b.platform=?2",
        params![installation, PLATFORM],
    )?;
    if retry {
        tx.execute(
            "UPDATE people.scan SET state='pending',error=NULL WHERE state='failed'",
            [],
        )?;
    }
    tx.commit()?;
    Ok(())
}

fn status(conn: &Connection, installation: &str) -> Result<Value> {
    Ok(conn.query_row(
        "SELECT (SELECT paused FROM people.settings),count(*),
                count(*) FILTER(WHERE s.state='done'),count(*) FILTER(WHERE s.state='failed'),
                count(*) FILTER(WHERE s.state='pending' AND COALESCE(o.available,a.available)=1),
                (SELECT count(*) FROM people.face),
                (SELECT a.filename || ' — ' || s.error FROM people.scan s JOIN asset a ON a.id=s.asset WHERE s.state='failed' LIMIT 1),
                (SELECT count(*) FROM people.review),
                (SELECT count(*) FROM people.visibility WHERE decision!='restored'),
                (SELECT count(*) FROM people.face WHERE asset>(SELECT cursor FROM people.recheck))
         FROM people.scan s JOIN asset a ON a.id=s.asset AND a.fingerprint=s.fingerprint
         LEFT JOIN asset_observation o ON o.asset_id=a.id AND o.installation=?1 AND o.platform=?2",
        params![installation, PLATFORM],
        |r| Ok(json!({
            "paused": r.get::<_, bool>(0)?, "total": r.get::<_, i64>(1)?, "done": r.get::<_, i64>(2)?,
            "failed": r.get::<_, i64>(3)?, "pending": r.get::<_, i64>(4)?, "faces": r.get::<_, i64>(5)? - r.get::<_, i64>(8)?,
            "failure": r.get::<_, Option<String>>(6)?, "review": r.get::<_, i64>(7)?,
            "hidden": r.get::<_, i64>(8)?, "remaining": r.get::<_, i64>(9)?
        })),
    )?)
}

fn groups(conn: &Connection) -> Result<Value> {
    let mut q = conn.prepare(
        "SELECT p.id,p.name,g.photos,g.confirmed,g.cover
         FROM people.person p JOIN people.group_summary g ON g.person=p.id
         ORDER BY p.name IS NULL, p.canonical, g.photos DESC, p.id",
    )?;
    let rows = q.query_map([], |r| {
        Ok(json!({
            "id": r.get::<_, i64>(0)?, "name": r.get::<_, Option<String>>(1)?,
            "count": r.get::<_, i64>(2)?, "confirmed": r.get::<_, i64>(3)?, "cover": r.get::<_, i64>(4)?
        }))
    })?;
    Ok(Value::Array(rows.collect::<rusqlite::Result<_>>()?))
}

fn members(conn: &Connection, predicate: &str, fields: impl rusqlite::Params) -> Result<Value> {
    let mut q = conn.prepare(&format!(
        "SELECT f.id,f.person,f.confirmed,a.filename,f.x,f.y,f.width,f.height,v.id,r.person,r.uncertain,d.decision
         FROM people.face f JOIN people.scan s ON s.asset=f.asset
         LEFT JOIN people.visibility d ON d.face=f.id AND d.decision!='restored'
         LEFT JOIN people.review r ON r.face=f.id
         JOIN asset a ON a.id=s.asset AND a.fingerprint=s.fingerprint
         JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
         WHERE {predicate}
         ORDER BY r.uncertain DESC,f.confirmed,f.id"
    ))?;
    let rows = q.query_map(fields, |r| {
        Ok(json!({
            "id": r.get::<_, i64>(0)?, "person": r.get::<_, i64>(1)?, "confirmed": r.get::<_, bool>(2)?,
            "file": r.get::<_, String>(3)?, "x": r.get::<_, f32>(4)?, "y": r.get::<_, f32>(5)?,
            "width": r.get::<_, f32>(6)?, "height": r.get::<_, f32>(7)?, "variant": r.get::<_, i64>(8)?,
            "target": r.get::<_, Option<i64>>(9)?, "uncertain": r.get::<_, Option<bool>>(10)?,
            "hidden": r.get::<_, Option<String>>(11)?
        }))
    })?;
    Ok(Value::Array(rows.collect::<rusqlite::Result<_>>()?))
}

fn suggestions(conn: &Connection, person: i64) -> Result<Value> {
    let Some(examples) = References::named(conn, person)? else {
        return Ok(json!([]));
    };
    let mut q = conn.prepare(
        "SELECT f.id,f.person,a.filename,f.vector,v.id FROM people.person p
         CROSS JOIN people.visible f ON f.person=p.id
         JOIN people.scan s ON s.asset=f.asset JOIN asset a ON a.id=s.asset AND a.fingerprint=s.fingerprint
         JOIN variant v ON v.asset_id=a.id AND v.copy_number=0 AND v.deleted_at IS NULL
         WHERE p.name IS NULL AND NOT f.confirmed AND f.person!=?1 AND NOT EXISTS(SELECT 1 FROM people.visible own WHERE own.asset=f.asset AND own.person=?1)
           AND NOT EXISTS(SELECT 1 FROM people.rejected r WHERE r.person=?1 AND r.face=f.id)")?;
    let mut rows = q.query([person])?;
    let mut ranked = Vec::new();
    while let Some(row) = rows.next()? {
        let v = vector(row.get_ref(3)?.as_blob()?);
        let score = examples.score(&v);
        if score >= 0.30 {
            ranked.push((score, json!({
                "id": row.get::<_, i64>(0)?, "person": row.get::<_, i64>(1)?, "file": row.get::<_, String>(2)?,
                "confirmed": false, "variant": row.get::<_, i64>(4)?
            })));
        }
    }
    ranked.sort_by(|a, b| b.0.total_cmp(&a.0));
    Ok(Value::Array(
        ranked
            .into_iter()
            .take(100)
            .map(|(_, value)| value)
            .collect(),
    ))
}

fn detach_hidden(conn: &Connection, person: i64, other: i64, face: Option<i64>) -> Result<()> {
    let mut q = conn.prepare(
        "SELECT f.id FROM people.face f JOIN people.visibility v ON v.face=f.id
         JOIN people.face o ON o.asset=f.asset AND o.person=?2
         WHERE f.person=?1 AND v.decision!='restored' AND (?3 IS NULL OR o.id=?3)",
    )?;
    let ids = q
        .query_map(params![person, other, face], |r| r.get::<_, i64>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for id in ids {
        conn.execute("INSERT INTO people.person DEFAULT VALUES", [])?;
        conn.execute(
            "UPDATE people.face SET person=?2,confirmed=0 WHERE id=?1",
            params![id, conn.last_insert_rowid()],
        )?;
    }
    Ok(())
}

const STALE_GROUP: &str = "This face group changed. Reopen People.";

fn confirm(conn: &Connection, person: i64, face: i64) -> Result<()> {
    ensure!(
        conn.execute(
            "UPDATE people.face SET confirmed=1 WHERE id=?1 AND person=?2
             AND EXISTS(SELECT 1 FROM people.visible WHERE id=?1)",
            params![face, person],
        )? == 1,
        STALE_GROUP
    );
    Ok(())
}

fn set_name(conn: &Connection, person: i64, face: i64, name: &str) -> Result<()> {
    let name = name.trim();
    ensure!(
        name.chars().count() <= 96 && !name.chars().any(char::is_control),
        "Choose a shorter name without control characters."
    );
    let label = (!name.is_empty()).then_some(name);
    let canonical = label.map(str::to_lowercase);
    let (exists, unnamed): (bool, bool) = conn
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM people.person WHERE id!=?1 AND canonical=?2),
                name IS NULL FROM people.person WHERE id=?1",
            params![person, canonical],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .context(STALE_GROUP)?;
    ensure!(
        !exists,
        "That name already exists. Include that person in the merge or check hidden detections."
    );
    conn.execute(
        "UPDATE people.person SET name=?2, canonical=?3 WHERE id=?1",
        params![person, label, canonical],
    )?;
    if label.is_some() && unnamed {
        confirm(conn, person, face)?;
    } else if label.is_none() {
        conn.execute(
            "UPDATE people.face SET confirmed=0 WHERE person=?1",
            [person],
        )?;
    }
    Ok(())
}

fn merge(conn: &Connection, groups: &[Group], name: &str) -> Result<()> {
    ensure!(groups.len() >= 2, "Select at least two groups.");
    let mut target = groups[0];
    let mut assets = HashMap::new();
    let mut labels = HashMap::new();
    let mut members = conn.prepare("SELECT asset FROM people.visible WHERE person=?1")?;
    for group in groups {
        let label: Option<String> = conn
            .query_row(
                "SELECT name FROM people.person WHERE id=?1",
                [group.id],
                |r| r.get(0),
            )
            .optional()?
            .context(STALE_GROUP)?;
        if let Some(label) = &label {
            ensure!(
                !name.trim().is_empty(),
                "Choose a name for the merged person."
            );
            if label.to_lowercase() == name.trim().to_lowercase() {
                target = *group;
            }
        }
        let label = label.unwrap_or_else(|| format!("Person {}", group.id));
        let mut count = 0;
        for asset in members.query_map([group.id], |r| r.get::<_, i64>(0))? {
            if let Some(other) = assets.insert(asset?, group.id) {
                ensure!(other != group.id, "Select each group only once.");
                anyhow::bail!(
                    "“{}” and “{}” appear in the same photo. Deselect one or separate the conflicting face first.",
                    labels[&other],
                    label
                );
            }
            count += 1;
        }
        ensure!(count == group.count, STALE_GROUP);
        labels.insert(group.id, label);
        confirm(conn, group.id, group.cover)?;
    }
    let into = target.id;
    if !name.trim().is_empty() {
        set_name(conn, into, target.cover, name)?;
    }
    for person in groups.iter().map(|g| g.id).filter(|id| *id != into) {
        detach_hidden(conn, person, into, None)?;
        detach_hidden(conn, into, person, None)?;
        conn.execute(
            "INSERT OR IGNORE INTO people.rejected(face,person) SELECT face,?2 FROM people.rejected WHERE person=?1",
            params![person, into],
        )?;
        conn.execute(
            "DELETE FROM people.rejected WHERE person=?2 AND face IN (SELECT id FROM people.face WHERE person IN (?1,?2))",
            params![person, into],
        )?;
        ensure!(
            conn.execute(
                "UPDATE people.face SET person=?2 WHERE person=?1",
                params![person, into]
            )? > 0,
            STALE_GROUP
        );
    }
    Ok(())
}

fn edit(conn: &mut Connection, action: Action) -> Result<()> {
    let tx = conn.transaction()?;
    match action {
        Action::Name { person, name, face } => set_name(&tx, person, face, &name)?,
        Action::Confirm { person, faces } => {
            for face in faces {
                confirm(&tx, person, face)?;
            }
        }
        Action::Separate { person, faces } => {
            ensure!(!faces.is_empty(), "Choose at least one face.");
            tx.execute("INSERT INTO people.person DEFAULT VALUES", [])?;
            let into = tx.last_insert_rowid();
            for face in faces {
                ensure!(
                    tx.execute(
                        "UPDATE people.face SET person=?3,confirmed=0 WHERE id=?1 AND person=?2
                         AND EXISTS(SELECT 1 FROM people.visible WHERE id=?1)",
                        params![face, person, into]
                    )? == 1,
                    STALE_GROUP
                );
                tx.execute(
                    "INSERT OR IGNORE INTO people.rejected(face,person) VALUES(?1,?2)",
                    params![face, person],
                )?;
            }
        }
        Action::Hide { person, faces } => {
            for face in faces {
                ensure!(
                    tx.execute(
                        "INSERT INTO people.visibility(face,decision)
                         SELECT id,'manual' FROM people.visible WHERE id=?1 AND person=?2
                         ON CONFLICT(face) DO UPDATE SET decision='manual'",
                        params![face, person],
                    )? == 1,
                    STALE_GROUP
                );
                learning::appearance(&tx, face)?;
            }
        }
        Action::Restore { faces } => {
            for face in faces {
                ensure!(
                    tx.execute("UPDATE people.visibility SET decision='restored' WHERE face=?1 AND decision!='restored'", [face])? == 1,
                    STALE_GROUP
                );
            }
        }
        Action::Remove { person, faces } => {
            for face in faces {
                ensure!(
                    tx.execute(
                        "DELETE FROM people.face WHERE id=?1 AND person=?2",
                        params![face, person]
                    )? == 1,
                    STALE_GROUP
                );
            }
        }
        Action::Move { face, person, into } => {
            ensure!(person != into, "Choose another group.");
            detach_hidden(&tx, into, person, Some(face))?;
            let overlap: bool = tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM people.face WHERE person=?2
                 AND asset=(SELECT asset FROM people.face WHERE id=?1))",
                params![face, into],
                |r| r.get(0),
            )?;
            ensure!(
                !overlap,
                "That person already appears in this photo. Correct the other face first."
            );
            ensure!(
                tx.execute(
                    "UPDATE people.face SET person=?3,confirmed=1 WHERE id=?1 AND person=?2
                         AND EXISTS(SELECT 1 FROM people.visible WHERE id=?1)",
                    params![face, person, into]
                )? == 1,
                STALE_GROUP
            );
            tx.execute(
                "DELETE FROM people.rejected WHERE face=?1 AND person=?2",
                params![face, into],
            )?;
            tx.execute(
                "INSERT OR IGNORE INTO people.rejected(face,person) VALUES(?1,?2)",
                params![face, person],
            )?;
        }
        Action::Merge { groups, name } => merge(&tx, &groups, &name)?,
        Action::Regroup { pairs } => learning::regroup(&tx, pairs)?,
        Action::Reject { person, face } => {
            ensure!(
                tx.execute(
                    "INSERT OR IGNORE INTO people.rejected(face,person)
                 SELECT id,?2 FROM people.visible WHERE id=?1 AND person!=?2 AND NOT confirmed",
                    params![face, person],
                )? == 1,
                STALE_GROUP
            );
        }
        _ => anyhow::bail!("Unknown people action."),
    }
    prune_groups(&tx)?;
    learning::schedule(&tx)?;
    tx.commit()?;
    Ok(())
}

impl Catalog {
    pub(super) fn people(&self, action: Action) -> Result<Value> {
        let mut index = self
            .people
            .lock()
            .map_err(|_| anyhow::anyhow!("The people index is unavailable."))?;
        if let Action::Open { directory, enable } = action {
            let mut conn = self.connection()?;
            if !index.open(&conn, &directory, enable)? {
                return Ok(Value::Null);
            }
            sync(&mut conn, &self.installation, false)?;
            index.references = None;
            return status(&conn, &self.installation);
        }
        ensure!(
            index.database.is_some(),
            "People is disabled for this catalogue."
        );
        if let Action::Step {
            models,
            runtime,
            variant,
        } = action
        {
            return index.step(self, &models, &runtime, variant);
        }
        let mut conn = self.connection()?;
        match action {
            Action::Status => status(&conn, &self.installation),
            Action::Sync { retry } => {
                sync(&mut conn, &self.installation, retry)?;
                index.references = None;
                status(&conn, &self.installation)
            }
            Action::Pause { paused } => {
                conn.execute("UPDATE people.settings SET paused=?1", [paused])?;
                if paused {
                    index.release();
                }
                status(&conn, &self.installation)
            }
            Action::Clear => {
                index.clear(&conn)?;
                Ok(Value::Null)
            }
            Action::Recheck => Ok(json!(learning::recheck(&mut conn, &mut index.references)?)),
            Action::Groups => groups(&conn),
            Action::Duplicates => {
                let groups = learning::unreviewed(&conn)?;
                drop(conn);
                Ok(json!(learning::duplicates(groups)))
            }
            Action::Review => members(&conn, "r.face IS NOT NULL AND d.face IS NULL", []),
            Action::Hidden => members(&conn, "d.face IS NOT NULL", []),
            Action::Photo { variant } => members(
                &conn,
                "d.face IS NULL AND f.asset=(SELECT asset_id FROM variant WHERE id=?1 AND deleted_at IS NULL)",
                [variant],
            ),
            Action::Members { person } => {
                members(&conn, "d.face IS NULL AND f.person=?1", [person])
            }
            Action::Suggestions { person } => suggestions(&conn, person),
            Action::Thumbnail { face } => {
                let bytes: Option<Vec<u8>> = conn
                    .query_row(
                        "SELECT jpeg FROM people.portrait WHERE face=?1",
                        [face],
                        |r| r.get(0),
                    )
                    .optional()?;
                Ok(json!(bytes.map(base64::encode)))
            }
            _ => {
                edit(&mut conn, action)?;
                index.references = None;
                Ok(Value::Null)
            }
        }
    }
}

pub(super) fn filter(ids: &[i64], confirmed: bool) -> String {
    if ids.is_empty() {
        return String::new();
    }
    let list = ids.iter().map(i64::to_string).collect::<Vec<_>>().join(",");
    let check = if confirmed { "AND f.confirmed=1" } else { "" };
    format!(
        " AND a.id IN (SELECT f.asset FROM people.visible f JOIN people.scan s ON s.asset=f.asset
                 JOIN asset source ON source.id=f.asset AND source.fingerprint=s.fingerprint
                 WHERE f.person IN ({list}) {check} GROUP BY f.asset HAVING count(*)={})",
        ids.len()
    )
}
