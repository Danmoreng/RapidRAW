CREATE TABLE asset_observation (
    asset_id INTEGER NOT NULL REFERENCES asset(id) ON DELETE CASCADE,
    installation TEXT NOT NULL,
    platform TEXT NOT NULL,
    available INTEGER NOT NULL CHECK (available IN (0, 1)),
    modified_ns INTEGER,
    PRIMARY KEY (asset_id, installation, platform)
) STRICT;

INSERT INTO schema_migration(version) VALUES (3);
