CREATE TABLE album (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    canonical_name TEXT NOT NULL UNIQUE,
    created_at INTEGER NOT NULL DEFAULT (unixepoch())
) STRICT;

CREATE TABLE album_member (
    album_id INTEGER NOT NULL REFERENCES album(id) ON DELETE CASCADE,
    variant_id INTEGER NOT NULL REFERENCES variant(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    PRIMARY KEY (album_id, variant_id),
    UNIQUE (album_id, position)
) STRICT;
CREATE INDEX album_by_variant ON album_member(variant_id, album_id);

CREATE VIRTUAL TABLE variant_text USING fts5(
    filename, tags, camera, lens, capture_date, tokenize = 'unicode61 remove_diacritics 2'
);

CREATE VIEW variant_search_text AS
SELECT v.id, v.asset_id, a.filename, e.camera, e.lens, e.capture_date,
       (SELECT group_concat(t.label, ' ') FROM assigned_tag t WHERE t.variant_id = v.id AND t.accepted = 1) AS tags
FROM variant v JOIN asset a ON a.id = v.asset_id
LEFT JOIN asset_exif e ON e.asset_id = a.id
WHERE v.deleted_at IS NULL;

INSERT INTO variant_text(rowid, filename, tags, camera, lens, capture_date)
SELECT id, filename, tags, camera, lens, capture_date FROM variant_search_text;

INSERT INTO schema_migration(version) VALUES (7);
