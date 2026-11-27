CREATE TABLE sidecar_conflict (
    id INTEGER PRIMARY KEY,
    asset_id INTEGER NOT NULL REFERENCES asset(id) ON DELETE CASCADE,
    variant_id INTEGER REFERENCES variant(id) ON DELETE SET NULL,
    format TEXT NOT NULL CHECK (format IN ('compose', 'rapidraw', 'xmp')),
    relative_path TEXT NOT NULL,
    fingerprint BLOB NOT NULL CHECK (length(fingerprint) = 32),
    payload BLOB NOT NULL,
    catalogue_revision INTEGER,
    observed_at INTEGER NOT NULL DEFAULT (unixepoch()),
    UNIQUE (asset_id, format, relative_path, fingerprint)
) STRICT;

INSERT INTO schema_migration(version) VALUES (4);
