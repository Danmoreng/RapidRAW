CREATE TABLE embedding_profile (
    id TEXT PRIMARY KEY,
    manifest TEXT NOT NULL CHECK (json_valid(manifest)),
    preview_policy TEXT NOT NULL,
    dimensions INTEGER NOT NULL CHECK (dimensions > 0)
) STRICT;

CREATE TABLE embedding_job (
    asset_id INTEGER NOT NULL REFERENCES asset(id) ON DELETE CASCADE,
    profile_id TEXT NOT NULL REFERENCES embedding_profile(id) ON DELETE CASCADE,
    fingerprint BLOB NOT NULL CHECK (length(fingerprint) = 32),
    state TEXT NOT NULL CHECK (state IN ('pending', 'running', 'indexed', 'failed')),
    generation INTEGER NOT NULL DEFAULT 0 CHECK (generation >= 0),
    vector BLOB,
    error TEXT,
    updated_at INTEGER NOT NULL DEFAULT (unixepoch()),
    PRIMARY KEY (asset_id, profile_id),
    CHECK ((state = 'indexed' AND vector IS NOT NULL) OR (state != 'indexed' AND vector IS NULL))
) STRICT;
CREATE INDEX embedding_pending ON embedding_job(profile_id, state, asset_id);

INSERT INTO schema_migration(version) VALUES (5);
