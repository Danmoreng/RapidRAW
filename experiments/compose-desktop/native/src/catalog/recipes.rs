use std::{
    collections::HashSet,
    fs,
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use rusqlite::{Connection, OptionalExtension, Row, TransactionBehavior, params};
use serde::{Deserialize, Serialize};

use crate::healing::HealingStroke;
use crate::masks::{self, LocalMask};
use crate::recipe::Edit;
use crate::sidecar::{
    ColorLabel, Flag, Organization, Sidecar, catalogue_recipe_version, clean_tags, from_compose,
};

use super::{
    Catalog, PLATFORM,
    imported_photo::{color_code, stamp},
    inventory,
};

#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct RecipeVersion {
    pub variant: i64,
    pub revision: i64,
}

#[derive(Serialize, Deserialize)]
pub(super) struct RecipeData {
    values: Vec<f32>,
    rating: u8,
    flag: i32,
    color_label: i32,
    tags: Vec<String>,
    healing: Vec<HealingStroke>,
    #[serde(default)]
    masks: Vec<LocalMask>,
}

impl TryFrom<RecipeData> for Sidecar {
    type Error = anyhow::Error;

    fn try_from(data: RecipeData) -> Result<Self> {
        ensure!(data.rating <= 5, "The photo rating is out of range.");
        let flag = match data.flag {
            0 => None,
            1 => Some(Flag::Pick),
            2 => Some(Flag::Reject),
            _ => anyhow::bail!("Invalid photo flag."),
        };
        let edit = Edit::from_wire(&data.values).context("Unsupported catalogue edit parameters.")?;
        for stroke in &data.healing {
            stroke.validate()?;
        }
        masks::validate(&data.masks)?;
        Ok(Self {
            version: catalogue_recipe_version(edit, &data.masks, &data.healing),
            edit,
            rating: data.rating,
            flag,
            organization: Organization {
                color_label: ColorLabel::from_code(data.color_label)?,
                tags: clean_tags(data.tags.iter().map(String::as_str)),
            },
            healing: data.healing,
            masks: data.masks,
        })
    }
}

impl From<Sidecar> for RecipeData {
    fn from(sidecar: Sidecar) -> Self {
        Self {
            values: sidecar.edit.values().to_vec(),
            rating: sidecar.rating,
            flag: Flag::code(sidecar.flag),
            color_label: color_code(sidecar.organization.color_label),
            tags: sidecar.organization.tags,
            healing: sidecar.healing,
            masks: sidecar.masks,
        }
    }
}

#[derive(Serialize)]
pub(super) struct RecipeSnapshot {
    version: RecipeVersion,
    saved: bool,
    recipe: RecipeData,
}

#[derive(Serialize)]
pub(super) struct CopySnapshot {
    copy: u32,
    version: RecipeVersion,
}

pub(super) struct LocatedPath {
    pub root: String,
    pub phase: String,
    pub canonical: PathBuf,
    pub relative: String,
}

impl LocatedPath {
    pub fn is_ready(&self) -> bool {
        self.phase == "ready"
    }
}

struct StoredVariant {
    version: RecipeVersion,
    was_saved: bool,
    json: String,
    render_error: Option<String>,
}

impl StoredVariant {
    fn read(row: &Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            version: RecipeVersion {
                variant: row.get(0)?,
                revision: row.get(1)?,
            },
            was_saved: row.get(2)?,
            json: row.get(3)?,
            render_error: row.get(4)?,
        })
    }

    fn require_version(&self, expected: Option<RecipeVersion>) -> Result<()> {
        ensure!(
            expected == Some(self.version),
            "This photo recipe changed elsewhere. Reload it before saving."
        );
        Ok(())
    }

    fn require_supported(&self) -> Result<()> {
        if let Some(error) = &self.render_error {
            anyhow::bail!("This recipe is preserved in the catalogue. {error}");
        }
        Ok(())
    }
}

struct RootBinding {
    id: String,
    phase: String,
    shown: PathBuf,
    canonical: PathBuf,
}

impl Catalog {
    fn bound_roots(&self) -> Result<Vec<RootBinding>> {
        let conn = self.connection()?;
        let mut query = conn.prepare(
            "SELECT r.id, r.phase, b.path, b.canonical_path
             FROM library_root r JOIN root_binding b ON r.id = b.root_id
             WHERE b.installation = ?1 AND b.platform = ?2",
        )?;
        let branches = query.query_map(params![self.installation, PLATFORM], |row| {
            let shown: String = row.get(2)?;
            let canonical: String = row.get(3)?;
            Ok(RootBinding {
                id: row.get(0)?,
                phase: row.get(1)?,
                shown: PathBuf::from(shown),
                canonical: PathBuf::from(canonical),
            })
        })?;
        branches
            .collect::<rusqlite::Result<Vec<_>>>()
            .map_err(Into::into)
    }

    pub(super) fn locate(&self, path: &Path) -> Result<Option<LocatedPath>> {
        let branches = self.bound_roots()?;
        if branches.is_empty() {
            return Ok(None);
        }
        let absolute = if path.is_absolute() {
            path.to_path_buf()
        } else {
            std::env::current_dir()?.join(path)
        };
        let observed = match fs::canonicalize(&absolute) {
            Ok(actual) => Some(actual),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(error) => return Err(error).context("Could not resolve the photo path."),
        };
        if let Some(actual) = &observed {
            let escapes_root = branches.iter().any(|branch| {
                (absolute.starts_with(&branch.canonical) || absolute.starts_with(&branch.shown))
                    && !actual.starts_with(&branch.canonical)
            });
            ensure!(!escapes_root, "This path leads outside its catalogue root.");
        }
        for branch in branches {
            let (file, root) = match &observed {
                Some(actual) => (actual.as_path(), branch.canonical.as_path()),
                None if absolute.starts_with(&branch.canonical) => {
                    (absolute.as_path(), branch.canonical.as_path())
                }
                None => (absolute.as_path(), branch.shown.as_path()),
            };
            if file.starts_with(root) {
                let relative = if file == root {
                    String::new()
                } else {
                    inventory::relative(root, file)?
                };
                return Ok(Some(LocatedPath {
                    root: branch.id,
                    phase: branch.phase,
                    canonical: branch.canonical,
                    relative,
                }));
            }
        }
        Ok(None)
    }

    pub(super) fn load_recipe(&self, path: &Path, copy: u32) -> Result<Option<RecipeSnapshot>> {
        let Some(location) = self.locate(path)? else {
            return Ok(None);
        };
        if !location.is_ready() {
            return Ok(None);
        }
        let mut conn = self.connection()?;
        let tx = conn.transaction()?;
        require_binding(&tx, &location, &self.installation)?;
        let asset = asset_at(&tx, &location, &self.installation)?;
        let stored = variant(&tx, asset, copy)?;
        stored.require_supported()?;
        Ok(Some(RecipeSnapshot {
            version: stored.version,
            saved: stored.was_saved,
            recipe: from_compose(stored.json.as_bytes())?.into(),
        }))
    }

    pub(super) fn save_recipe(
        &self,
        path: &Path,
        copy: u32,
        expected: Option<RecipeVersion>,
        input: RecipeData,
    ) -> Result<Option<RecipeVersion>> {
        let Some(location) = self.writable_location(path, expected)? else {
            return Ok(None);
        };
        let recipe = Sidecar::try_from(input)?;
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, &location, &self.installation)?;
        let stored = variant(&tx, asset_at(&tx, &location, &self.installation)?, copy)?;
        stored.require_version(expected)?;
        stored.require_supported()?;
        let next: i64 = tx.query_row(
            "UPDATE variant SET revision = revision + 1, saved_recipe = 1, recipe_json = ?2,
             rating = ?3, flag = ?4, color_label = ?5, updated_at = unixepoch()
             WHERE id = ?1 RETURNING revision",
            params![
                stored.version.variant,
                serde_json::to_string(&recipe)?,
                recipe.rating,
                Flag::code(recipe.flag),
                color_code(recipe.organization.color_label),
            ],
            |row| row.get(0),
        )?;
        update_tags(&tx, stored.version.variant, &recipe.organization.tags)?;
        super::text_search::refresh_text_variant(&tx, stored.version.variant)?;
        tx.commit()?;
        Ok(Some(RecipeVersion {
            revision: next,
            ..stored.version
        }))
    }

    pub(super) fn create_copy(
        &self,
        path: &Path,
        source_copy: u32,
        expected: Option<RecipeVersion>,
        input: RecipeData,
    ) -> Result<Option<CopySnapshot>> {
        let Some(location) = self.writable_location(path, expected)? else {
            return Ok(None);
        };
        let recipe = Sidecar::try_from(input)?;
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, &location, &self.installation)?;
        let asset = asset_at(&tx, &location, &self.installation)?;
        let original = variant(&tx, asset, source_copy)?;
        original.require_version(expected)?;
        original.require_supported()?;
        let copy = tx
            .query_row(
                "SELECT max(copy_number) FROM variant WHERE asset_id = ?1",
                [asset],
                |row| row.get::<_, u32>(0),
            )?
            .checked_add(1)
            .context("Too many virtual copies.")?;
        let id = tx.query_row(
            "INSERT INTO variant(asset_id, copy_number, saved_recipe, recipe_json, rating, flag, color_label)
             VALUES (?1, ?2, 1, ?3, ?4, ?5, ?6) RETURNING id",
            params![
                asset, copy, serde_json::to_string(&recipe)?, recipe.rating,
                Flag::code(recipe.flag), color_code(recipe.organization.color_label),
            ],
            |row| row.get(0),
        )?;
        tx.execute(
            "INSERT INTO assigned_tag(variant_id, canonical, label, provenance, accepted)
             SELECT ?2, canonical, label, provenance, accepted FROM assigned_tag WHERE variant_id = ?1 AND accepted = 1",
            params![original.version.variant, id],
        )?;
        update_tags(&tx, id, &recipe.organization.tags)?;
        super::text_search::refresh_text_variant(&tx, id)?;
        tx.commit()?;
        Ok(Some(CopySnapshot {
            copy,
            version: RecipeVersion {
                variant: id,
                revision: 1,
            },
        }))
    }

    pub(super) fn remove_copy(
        &self,
        path: &Path,
        copy: u32,
        expected: Option<RecipeVersion>,
    ) -> Result<bool> {
        ensure!(copy > 0, "Only a virtual copy can be removed.");
        let Some(location) = self.writable_location(path, expected)? else {
            return Ok(false);
        };
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, &location, &self.installation)?;
        let stored = variant(&tx, asset_at(&tx, &location, &self.installation)?, copy)?;
        stored.require_version(expected)?;
        tx.execute(
            "UPDATE variant SET deleted_at = unixepoch(), revision = revision + 1 WHERE id = ?1",
            [stored.version.variant],
        )?;
        tx.execute(
            "DELETE FROM album_member WHERE variant_id = ?1",
            [stored.version.variant],
        )?;
        tx.execute(
            "DELETE FROM variant_text WHERE rowid = ?1",
            [stored.version.variant],
        )?;
        tx.commit()?;
        Ok(true)
    }

    pub(super) fn trash_photo(
        &self,
        path: &Path,
        expected: Option<RecipeVersion>,
    ) -> Result<Option<String>> {
        ensure!(
            inventory::photo_kind(path).is_some(),
            "Unsupported photo type."
        );
        let Some(location) = self.writable_location(path, expected)? else {
            crate::platform::trash_photo(path)?;
            return Ok(None);
        };
        let mut conn = self.connection()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        require_binding(&tx, &location, &self.installation)?;
        let asset = asset_at(&tx, &location, &self.installation)?;
        let original = variant(&tx, asset, 0)?;
        original.require_version(expected)?;
        tx.execute(
            "UPDATE variant SET deleted_at = unixepoch(), revision = revision + 1 WHERE id = ?1",
            [original.version.variant],
        )?;
        tx.execute(
            "INSERT INTO asset_observation(asset_id, installation, platform, available, modified_ns)
             SELECT id, ?2, ?3, 0, modified_ns FROM asset WHERE id = ?1
             ON CONFLICT(asset_id, installation, platform) DO UPDATE SET available = 0",
            params![asset, self.installation, PLATFORM],
        )?;
        crate::platform::trash_photo(path)?;
        Ok(tx
            .commit()
            .err()
            .map(|error| format!("Refresh the catalogue. {error}")))
    }

    fn writable_location(
        &self,
        path: &Path,
        expected: Option<RecipeVersion>,
    ) -> Result<Option<LocatedPath>> {
        let Some(location) = self.locate(path)? else {
            ensure!(
                expected.is_none(),
                "This photo's catalogue root has moved. Reload its new location."
            );
            return Ok(None);
        };
        ensure!(
            location.is_ready(),
            "Finish importing this catalogue root before editing its photos."
        );
        Ok(Some(location))
    }
}

pub(super) fn require_binding(
    conn: &Connection,
    location: &LocatedPath,
    installation: &str,
) -> Result<()> {
    let path = location
        .canonical
        .to_str()
        .context("The catalogue path is not UTF-8.")?;
    let current: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM root_binding b JOIN library_root r ON r.id = b.root_id
         WHERE r.phase = 'ready' AND r.id = ?1 AND b.installation = ?2 AND b.platform = ?3
           AND b.canonical_path = ?4)",
        params![location.root, installation, PLATFORM, path],
        |row| row.get(0),
    )?;
    ensure!(
        current,
        "This catalogue location changed. Reload it before continuing."
    );
    Ok(())
}

fn asset_at(conn: &Connection, location: &LocatedPath, installation: &str) -> Result<i64> {
    let (id, available, size, modified): (i64, bool, i64, Option<i64>) = conn
        .query_row(
            "SELECT a.id, COALESCE(o.available, a.available), a.bytes,
                CASE WHEN o.asset_id IS NULL THEN a.modified_ns ELSE o.modified_ns END
         FROM asset a LEFT JOIN asset_observation o
           ON o.asset_id = a.id AND o.installation = ?3 AND o.platform = ?4
         WHERE a.root_id = ?1 AND a.relative_path = ?2",
            params![location.root, location.relative, installation, PLATFORM],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
        )
        .optional()?
        .context("This photo has not been added to the catalogue.")?;
    ensure!(
        available && stamp(&location.canonical, &location.relative).ok() == Some((size, modified)),
        "This photo file is unavailable or has changed. Refresh its catalogue folder."
    );
    Ok(id)
}

fn variant(conn: &Connection, asset: i64, copy: u32) -> Result<StoredVariant> {
    conn.query_row(
        "SELECT id, revision, saved_recipe, recipe_json, render_error FROM variant
         WHERE asset_id = ?1 AND copy_number = ?2 AND deleted_at IS NULL",
        params![asset, copy],
        StoredVariant::read,
    )
    .optional()?
    .context("The catalogue recipe could not be found.")
}

fn update_tags(conn: &Connection, variant: i64, tags: &[String]) -> Result<()> {
    let mut select =
        conn.prepare("SELECT canonical FROM assigned_tag WHERE variant_id = ?1 AND accepted = 1")?;
    let previous = select
        .query_map([variant], |row| row.get(0))?
        .collect::<rusqlite::Result<HashSet<String>>>()?;
    let normalized: HashSet<_> = tags.iter().map(|tag| tag.to_lowercase()).collect();
    for tag in previous.difference(&normalized) {
        conn.execute(
            "UPDATE assigned_tag SET accepted = 0 WHERE variant_id = ?1 AND canonical = ?2",
            params![variant, tag],
        )?;
    }
    for label in tags {
        let canonical = label.to_lowercase();
        if !previous.contains(&canonical) {
            conn.execute(
                "INSERT INTO assigned_tag(variant_id, canonical, label, provenance, accepted)
                 VALUES (?1, ?2, ?3, 'manual', 1)
                 ON CONFLICT(variant_id, canonical, provenance)
                 DO UPDATE SET label = excluded.label, accepted = 1",
                params![variant, canonical, label],
            )?;
        }
    }
    Ok(())
}
