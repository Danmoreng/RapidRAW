CREATE TABLE catalog_identity (
    id TEXT PRIMARY KEY CHECK (length(id) = 32),
    created_at INTEGER NOT NULL DEFAULT (unixepoch())
) STRICT;
INSERT INTO catalog_identity(id) VALUES (lower(hex(randomblob(16))));

CREATE TABLE schema_migration (
    version INTEGER PRIMARY KEY,
    applied_at INTEGER NOT NULL DEFAULT (unixepoch())
) STRICT;
INSERT INTO schema_migration(version) VALUES (1);

CREATE TABLE library_root (
    id TEXT PRIMARY KEY CHECK (length(id) = 32),
    label TEXT NOT NULL,
    phase TEXT NOT NULL CHECK (phase IN ('enumerating', 'importing', 'ready')),
    discovery_warnings TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(discovery_warnings)),
    created_at INTEGER NOT NULL DEFAULT (unixepoch())
) STRICT;

CREATE TABLE root_binding (
    root_id TEXT NOT NULL REFERENCES library_root(id) ON DELETE CASCADE,
    installation TEXT NOT NULL,
    platform TEXT NOT NULL,
    path TEXT NOT NULL,
    canonical_path TEXT NOT NULL,
    PRIMARY KEY (root_id, installation, platform),
    UNIQUE (installation, platform, canonical_path)
) STRICT;

CREATE TABLE migration_item (
    root_id TEXT NOT NULL REFERENCES library_root(id) ON DELETE CASCADE,
    relative_path TEXT NOT NULL,
    sidecars TEXT NOT NULL CHECK (json_valid(sidecars)),
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'done', 'blocked')),
    error TEXT,
    PRIMARY KEY (root_id, relative_path)
) STRICT;
CREATE INDEX migration_pending ON migration_item(root_id, state, relative_path);

CREATE TABLE asset (
    id INTEGER PRIMARY KEY,
    root_id TEXT NOT NULL REFERENCES library_root(id) ON DELETE RESTRICT,
    relative_path TEXT NOT NULL,
    parent_path TEXT NOT NULL,
    filename TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('cr3', 'jpeg', 'png')),
    bytes INTEGER NOT NULL CHECK (bytes >= 0),
    modified_ns INTEGER,
    fingerprint BLOB NOT NULL CHECK (length(fingerprint) = 32),
    modified_at INTEGER NOT NULL DEFAULT (unixepoch()),
    UNIQUE (root_id, relative_path)
) STRICT;
CREATE INDEX asset_location ON asset(root_id, parent_path, filename);
CREATE INDEX asset_content ON asset(root_id, fingerprint);

CREATE TABLE variant (
    id INTEGER PRIMARY KEY,
    asset_id INTEGER NOT NULL REFERENCES asset(id) ON DELETE CASCADE,
    copy_number INTEGER NOT NULL CHECK (copy_number >= 0),
    legacy_copy_key TEXT,
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1),
    saved_recipe INTEGER NOT NULL CHECK (saved_recipe IN (0, 1)),
    recipe_json TEXT NOT NULL CHECK (json_valid(recipe_json)),
    render_error TEXT,
    rating INTEGER NOT NULL CHECK (rating BETWEEN 0 AND 5),
    flag INTEGER NOT NULL CHECK (flag BETWEEN 0 AND 2),
    color_label INTEGER NOT NULL CHECK (color_label BETWEEN 0 AND 5),
    updated_at INTEGER NOT NULL DEFAULT (unixepoch()),
    UNIQUE (asset_id, copy_number),
    UNIQUE (asset_id, legacy_copy_key)
) STRICT;
CREATE INDEX variant_metadata ON variant(rating, flag, color_label, id);

CREATE TABLE imported_sidecar (
    id INTEGER PRIMARY KEY,
    variant_id INTEGER NOT NULL REFERENCES variant(id) ON DELETE CASCADE,
    relative_path TEXT NOT NULL,
    format TEXT NOT NULL CHECK (format IN ('compose', 'rapidraw', 'xmp')),
    fingerprint BLOB NOT NULL CHECK (length(fingerprint) = 32),
    payload BLOB NOT NULL,
    selected_recipe INTEGER NOT NULL CHECK (selected_recipe IN (0, 1)),
    imported_revision INTEGER NOT NULL,
    imported_at INTEGER NOT NULL DEFAULT (unixepoch()),
    UNIQUE (variant_id, format, relative_path, fingerprint)
) STRICT;

CREATE TABLE assigned_tag (
    variant_id INTEGER NOT NULL REFERENCES variant(id) ON DELETE CASCADE,
    canonical TEXT NOT NULL,
    label TEXT NOT NULL,
    provenance TEXT NOT NULL CHECK (provenance IN ('manual', 'legacy_unknown', 'xmp')),
    accepted INTEGER NOT NULL DEFAULT 1 CHECK (accepted IN (0, 1)),
    PRIMARY KEY (variant_id, canonical, provenance)
) STRICT;
CREATE INDEX tag_lookup ON assigned_tag(canonical, accepted, variant_id);
