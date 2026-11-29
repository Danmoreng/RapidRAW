CREATE TABLE asset_description (
    asset_id INTEGER PRIMARY KEY REFERENCES asset(id) ON DELETE CASCADE,
    title TEXT,
    author TEXT,
    copyright TEXT,
    comment TEXT
) STRICT;

INSERT INTO schema_migration(version) VALUES (8);
