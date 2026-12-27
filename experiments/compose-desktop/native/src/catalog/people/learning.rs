use std::{
    cmp::Reverse,
    collections::{BTreeMap, HashMap, HashSet},
};

use anyhow::{Context, Result, ensure};
use rayon::prelude::*;
use rusqlite::{Connection, OptionalExtension, params};

use super::{Duplicate, Group};
use crate::people::Vector;

const EXAMPLES: usize = 24;
const MARGIN: f32 = 0.04;
const DUPLICATE: f32 = 0.70;

pub(super) fn vector(bytes: &[u8]) -> Vector {
    std::array::from_fn(|i| f32::from_le_bytes(bytes[i * 4..i * 4 + 4].try_into().unwrap()))
}

fn similarity(a: &Vector, b: &Vector) -> f32 {
    let mut lanes = [0.0; 8];
    for (x, y) in a.as_chunks::<8>().0.iter().zip(b.as_chunks::<8>().0) {
        for i in 0..8 {
            lanes[i] += x[i] * y[i];
        }
    }
    lanes.into_iter().sum()
}

fn representatives(samples: &mut Vec<Vector>) {
    if samples.len() <= EXAMPLES {
        return;
    }
    let mut center = [0.0; 128];
    for sample in samples.iter() {
        for (sum, x) in center.iter_mut().zip(sample) {
            *sum += x;
        }
    }
    let mut nearest = vec![f32::NEG_INFINITY; samples.len()];
    let mut next = samples
        .iter()
        .enumerate()
        .max_by(|(_, a), (_, b)| similarity(a, &center).total_cmp(&similarity(b, &center)))
        .unwrap()
        .0;
    for i in 0..EXAMPLES {
        samples.swap(i, next);
        nearest.swap(i, next);
        next = i + 1;
        for j in i + 1..samples.len() {
            nearest[j] = nearest[j].max(similarity(&samples[i], &samples[j]));
            if nearest[j] < nearest[next] {
                next = j;
            }
        }
        if nearest[next] >= 0.94 {
            samples.truncate(i + 1);
            return;
        }
    }
    samples.truncate(EXAMPLES);
}

#[derive(Default)]
pub(super) struct Examples {
    named: bool,
    positive: Vec<Vector>,
    negative: Vec<Vector>,
    assets: HashSet<i64>,
}

impl Examples {
    pub fn score(&self, face: &Vector) -> f32 {
        let best = self
            .positive
            .iter()
            .map(|v| similarity(v, face))
            .fold(0.0, f32::max);
        if best >= 0.30
            && self
                .negative
                .iter()
                .any(|v| similarity(v, face) + MARGIN >= best)
        {
            return 0.0;
        }
        best
    }
}

#[derive(Default)]
pub(super) struct Match {
    person: Option<i64>,
    named: bool,
    score: f32,
    second: f32,
}

impl Match {
    fn best(pool: &BTreeMap<i64, Examples>, face: &Vector) -> Self {
        let mut best = Self::default();
        for (&person, examples) in pool {
            let score = examples.score(face);
            if score > best.score {
                best.second = best.score;
                best.score = score;
                best.person = Some(person);
                best.named = examples.named;
            } else {
                best.second = best.second.max(score);
            }
        }
        best
    }

    pub fn confident(&self) -> Option<i64> {
        self.person
            .filter(|_| self.score >= 0.48 && self.score - self.second >= MARGIN)
    }

    pub fn review(&self, conn: &Connection, face: i64, assigned: Option<i64>) -> Result<()> {
        let confident = self.confident();
        if assigned.is_some() && assigned == confident {
            return Ok(());
        }
        let Some(person) = assigned.or(self.person.filter(|_| self.named && self.score >= 0.42))
        else {
            return Ok(());
        };
        conn.execute(
            "INSERT INTO people.review(face,person,uncertain)
             SELECT f.id,?2,?3 FROM people.visible f WHERE f.id=?1 AND NOT f.confirmed
             AND NOT EXISTS(SELECT 1 FROM people.rejected r WHERE r.face=f.id AND r.person=?2)
             AND NOT EXISTS(SELECT 1 FROM people.visible o WHERE o.asset=f.asset AND o.person=?2 AND o.id!=f.id)",
            params![face, person, assigned.is_some() || confident.is_none()],
        )?;
        Ok(())
    }
}

#[derive(Default)]
pub(super) struct References {
    confirmed: BTreeMap<i64, Examples>,
    clusters: BTreeMap<i64, Examples>,
    objects: Vec<Vec<u8>>,
}

impl References {
    fn examples(conn: &Connection, scanning: bool, person: Option<i64>) -> Result<Self> {
        let mut refs = Self::default();
        let mut q = conn.prepare(
            "SELECT p.id,p.name IS NOT NULL,f.vector,f.confirmed
             FROM people.person p CROSS JOIN people.visible f ON f.person=p.id
             WHERE (?2 IS NULL OR p.id=?2) AND (f.confirmed OR (?1 AND p.name IS NULL
               AND f.id IN (SELECT cover FROM people.group_summary)))
             ORDER BY p.id,f.id",
        )?;
        let mut rows = q.query(params![scanning, person])?;
        while let Some(row) = rows.next()? {
            let pool = if row.get::<_, bool>(3)? {
                &mut refs.confirmed
            } else {
                &mut refs.clusters
            };
            let examples = pool.entry(row.get(0)?).or_default();
            examples.named = row.get(1)?;
            examples.positive.push(vector(row.get_ref(2)?.as_blob()?));
        }
        let mut q = conn.prepare(
            "SELECT r.person,f.vector FROM people.rejected r JOIN people.face f ON f.id=r.face
             WHERE (?1 IS NULL OR r.person=?1)
               AND NOT EXISTS(SELECT 1 FROM people.visibility v WHERE v.face=f.id AND v.decision='manual')
             ORDER BY r.person,r.face",
        )?;
        let mut rows = q.query([person])?;
        while let Some(row) = rows.next()? {
            let id = row.get(0)?;
            if let Some(examples) = refs
                .confirmed
                .get_mut(&id)
                .or_else(|| refs.clusters.get_mut(&id))
            {
                examples.negative.push(vector(row.get_ref(1)?.as_blob()?));
            }
        }
        for examples in refs
            .confirmed
            .values_mut()
            .chain(refs.clusters.values_mut())
        {
            representatives(&mut examples.positive);
            representatives(&mut examples.negative);
            examples.positive.shrink_to_fit();
            examples.negative.shrink_to_fit();
        }
        Ok(refs)
    }

    pub fn load(conn: &Connection, scanning: bool) -> Result<Self> {
        let mut refs = Self::examples(conn, scanning, None)?;
        if !refs.clusters.is_empty() {
            let mut query =
                conn.prepare("SELECT person,asset FROM people.visible WHERE NOT confirmed")?;
            let mut rows = query.query([])?;
            while let Some(row) = rows.next()? {
                if let Some(cluster) = refs.clusters.get_mut(&row.get::<_, i64>(0)?) {
                    cluster.assets.insert(row.get(1)?);
                }
            }
        }
        let mut q = conn.prepare(
            "SELECT a.pixels FROM people.visibility v JOIN people.appearance a ON v.face=a.face
             WHERE v.decision='manual'",
        )?;
        refs.objects = q
            .query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(refs)
    }

    pub fn named(conn: &Connection, person: i64) -> Result<Option<Examples>> {
        Ok(Self::examples(conn, false, Some(person))?
            .confirmed
            .remove(&person)
            .filter(|examples| examples.named))
    }

    pub fn record(&mut self, person: i64, asset: i64, face: Vector) {
        let cluster = self.clusters.entry(person).or_insert_with(|| Examples {
            positive: vec![face],
            ..Default::default()
        });
        cluster.assets.insert(asset);
    }

    pub fn identify(&self, face: &Vector) -> Match {
        Match::best(&self.confirmed, face)
    }

    pub fn cluster(&self, face: &Vector) -> Option<i64> {
        let best = Match::best(&self.clusters, face);
        best.confident().or_else(|| {
            if best.score < DUPLICATE {
                return None;
            }
            let tied: Vec<_> = self
                .clusters
                .iter()
                .filter_map(|(&id, group)| {
                    let score = group.score(face);
                    (best.score - score < MARGIN).then_some((id, group, score))
                })
                .collect();
            let &(winner, group, _) = tied
                .iter()
                .filter(|(_, _, score)| *score >= DUPLICATE)
                .max_by(|a, b| {
                    a.1.assets
                        .len()
                        .cmp(&b.1.assets.len())
                        .then_with(|| a.2.total_cmp(&b.2))
                        .then_with(|| b.0.cmp(&a.0))
                })?;
            tied.iter()
                .all(|&(id, other, _)| {
                    id == winner
                        || (group.assets.is_disjoint(&other.assets)
                            && other.score(&group.positive[0]) >= DUPLICATE)
                })
                .then_some(winner)
        })
    }

    pub fn is_object(&self, read: impl FnOnce() -> Result<Vec<u8>>) -> Result<bool> {
        if self.objects.is_empty() {
            return Ok(false);
        }
        let pixels = read()?;
        Ok(self.objects.iter().any(|sample| resembles(sample, &pixels)))
    }
}

pub(super) struct Cluster {
    group: Group,
    seed: Vector,
    assets: HashSet<i64>,
}

impl Cluster {
    fn match_score(&self, other: &Self) -> Option<f32> {
        let score = similarity(&self.seed, &other.seed);
        (score >= DUPLICATE && self.assets.is_disjoint(&other.assets)).then_some(score)
    }
}

pub(super) fn unreviewed(conn: &Connection) -> Result<Vec<Cluster>> {
    let mut q = conn.prepare(
        "WITH protected(person) AS (
           SELECT id FROM people.person WHERE name IS NOT NULL
           UNION SELECT person FROM people.face WHERE confirmed
           UNION SELECT person FROM people.rejected
           UNION SELECT person FROM people.face WHERE id IN (
             SELECT face FROM people.rejected UNION SELECT face FROM people.visibility UNION SELECT face FROM people.review
           )
         )
         SELECT g.person,g.cover,g.photos,seed.vector,f.asset FROM people.group_summary g
         JOIN people.face seed ON seed.id=g.cover JOIN people.face f ON f.person=g.person
         WHERE g.person NOT IN protected ORDER BY g.person",
    )?;
    let mut rows = q.query([])?;
    let mut groups: Vec<Cluster> = Vec::new();
    while let Some(row) = rows.next()? {
        let id = row.get(0)?;
        if groups.last().is_none_or(|c| c.group.id != id) {
            groups.push(Cluster {
                group: Group {
                    id,
                    cover: row.get(1)?,
                    count: row.get(2)?,
                },
                seed: vector(row.get_ref(3)?.as_blob()?),
                assets: HashSet::new(),
            });
        }
        groups.last_mut().unwrap().assets.insert(row.get(4)?);
    }
    Ok(groups)
}

pub(super) fn duplicates(mut groups: Vec<Cluster>) -> Vec<Duplicate> {
    groups.sort_by_key(|c| (Reverse(c.group.count), c.group.id));
    let mut targets: Vec<Cluster> = Vec::new();
    let mut pairs = Vec::new();
    for candidate in groups {
        let best = targets
            .par_iter_mut()
            .with_min_len(1024)
            .filter_map(|target| candidate.match_score(target).map(|score| (score, target)))
            .reduce_with(|a, b| if a.0 >= b.0 { a } else { b });
        if let Some((_, target)) = best {
            target.assets.extend(candidate.assets);
            pairs.push(Duplicate {
                source: candidate.group,
                target: target.group,
            });
        } else {
            targets.push(candidate);
        }
    }
    pairs.sort_by_key(|pair| (Reverse(pair.target.count), pair.target.id, pair.source.id));
    pairs
}

pub(super) fn regroup(conn: &Connection, pairs: Vec<Duplicate>) -> Result<()> {
    const STALE: &str = "The matches changed. Open Find duplicates again.";
    ensure!(!pairs.is_empty(), "Choose at least one match.");
    let mut groups: HashMap<_, _> = unreviewed(conn)?
        .into_iter()
        .map(|cluster| (cluster.group, cluster))
        .collect();
    let targets: HashSet<_> = pairs.iter().map(|pair| pair.target).collect();
    let mut update = conn.prepare("UPDATE people.face SET person=?2 WHERE person=?1")?;
    for pair in pairs {
        ensure!(!targets.contains(&pair.source), STALE);
        let source = groups.remove(&pair.source).context(STALE)?;
        let target = groups.get_mut(&pair.target).context(STALE)?;
        ensure!(source.match_score(target).is_some(), STALE);
        target.assets.extend(source.assets);
        update.execute(params![pair.source.id, pair.target.id])?;
    }
    let mut preserve = conn.prepare(
        "INSERT INTO people.group_cover(person,face) VALUES(?1,?2)
         ON CONFLICT(person) DO UPDATE SET face=excluded.face",
    )?;
    for group in targets {
        preserve.execute(params![group.id, group.cover])?;
    }
    Ok(())
}

pub(super) fn fingerprint(jpeg: &[u8]) -> Result<Vec<u8>> {
    Ok(
        image::load_from_memory_with_format(jpeg, image::ImageFormat::Jpeg)?
            .thumbnail_exact(12, 12)
            .into_rgb8()
            .into_raw(),
    )
}

pub(super) fn appearance(conn: &Connection, face: i64) -> Result<Vec<u8>> {
    if let Some(pixels) = conn
        .query_row(
            "SELECT pixels FROM people.appearance WHERE face=?1",
            [face],
            |r| r.get(0),
        )
        .optional()?
    {
        return Ok(pixels);
    }
    let jpeg: Vec<u8> = conn.query_row(
        "SELECT jpeg FROM people.portrait WHERE face=?1",
        [face],
        |r| r.get(0),
    )?;
    let pixels = fingerprint(&jpeg)?;
    conn.execute(
        "INSERT INTO people.appearance(face,pixels) VALUES(?1,?2)",
        params![face, pixels],
    )?;
    Ok(pixels)
}

fn resembles(a: &[u8], b: &[u8]) -> bool {
    let (mut ax, mut bx, mut aa, mut bb, mut ab) = (0, 0, 0, 0, 0);
    for (&x, &y) in a.iter().zip(b) {
        let (x, y) = (x as i32, y as i32);
        ax += x;
        bx += y;
        aa += x * x;
        bb += y * y;
        ab += x * y;
    }
    let n = a.len() as i32;
    let error = aa + bb - 2 * ab;
    if error > 16 * 16 * n {
        return false;
    }
    if error <= 3 * 3 * n {
        return true;
    }
    let variance = |sum: i32, squares: i32| squares as f32 - (sum as f32).powi(2) / n as f32;
    let covariance = ab as f32 - ax as f32 * bx as f32 / n as f32;
    covariance > 0.94 * (variance(ax, aa) * variance(bx, bb)).sqrt()
}

pub(super) fn schedule(conn: &Connection) -> Result<()> {
    conn.execute_batch(
        "DELETE FROM people.review AS r WHERE NOT EXISTS(
           SELECT 1 FROM people.visible f JOIN people.person owner ON owner.id=f.person
             JOIN people.person target ON target.id=r.person
           WHERE f.id=r.face AND NOT f.confirmed AND target.name IS NOT NULL
             AND (f.person=r.person OR (owner.name IS NULL AND EXISTS(
               SELECT 1 FROM people.visible p WHERE p.person=r.person AND p.confirmed)))
             AND NOT EXISTS(SELECT 1 FROM people.rejected e WHERE e.face=f.id AND e.person=r.person)
             AND NOT EXISTS(SELECT 1 FROM people.visible o WHERE o.asset=f.asset AND o.person=r.person AND o.id!=f.id)
         );
         DELETE FROM people.recheck;
         INSERT INTO people.recheck(id,cursor) SELECT 1,0 WHERE EXISTS(SELECT 1 FROM people.face);",
    )?;
    Ok(())
}

pub(super) fn recheck(conn: &mut Connection, refs: &mut Option<References>) -> Result<bool> {
    let cursor: Option<i64> = conn
        .query_row(
            "SELECT cursor FROM people.recheck WHERE (SELECT paused FROM people.settings)=0",
            [],
            |r| r.get(0),
        )
        .optional()?;
    let Some(cursor) = cursor else {
        return Ok(false);
    };
    if refs.is_none() {
        *refs = Some(References::load(conn, false)?);
    }
    let examples = refs.as_ref().unwrap();
    let mut last = cursor;
    let mut more = false;
    let mut batch = Vec::new();
    {
        let mut q = conn.prepare(
            "SELECT f.id,f.asset,f.vector,CASE WHEN p.name IS NOT NULL THEN f.person END,v.decision
             FROM people.face f JOIN people.person p ON p.id=f.person
             LEFT JOIN people.visibility v ON v.face=f.id
             WHERE f.asset>?1 AND NOT f.confirmed AND (v.decision IS NULL OR v.decision!='manual')
             ORDER BY f.asset",
        )?;
        let mut rows = q.query([cursor])?;
        while let Some(row) = rows.next()? {
            let asset = row.get(1)?;
            if asset != last && batch.len() >= 64 {
                more = true;
                break;
            }
            last = asset;
            batch.push((
                row.get(0)?,
                vector(row.get_ref(2)?.as_blob()?),
                row.get(3)?,
                row.get::<_, Option<String>>(4)?,
            ));
        }
    }
    let tx = conn.transaction()?;
    tx.execute(
        "DELETE FROM people.review WHERE face IN (SELECT id FROM people.face WHERE asset>?1 AND asset<=?2)",
        params![cursor, last],
    )?;
    let mut candidates = Vec::new();
    for (face, vector, assigned, decision) in batch {
        let hidden = decision.as_deref() == Some("automatic");
        if decision.as_deref() != Some("restored")
            && examples.is_object(|| appearance(&tx, face))?
        {
            if !hidden {
                tx.execute(
                    "INSERT INTO people.visibility(face,decision) VALUES(?1,'automatic')",
                    [face],
                )?;
            }
            continue;
        }
        if hidden {
            tx.execute("DELETE FROM people.visibility WHERE face=?1", [face])?;
        }
        candidates.push((face, examples.identify(&vector), assigned));
    }
    for (face, best, assigned) in candidates {
        best.review(&tx, face, assigned)?;
    }
    if more {
        tx.execute("UPDATE people.recheck SET cursor=?1", [last])?;
    } else {
        tx.execute("DELETE FROM people.recheck", [])?;
        *refs = None;
    }
    tx.commit()?;
    Ok(more)
}
