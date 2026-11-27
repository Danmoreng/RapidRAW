CREATE TABLE asset_exif (
    asset_id INTEGER PRIMARY KEY REFERENCES asset(id) ON DELETE CASCADE,
    capture_date TEXT CHECK (length(capture_date) = 10),
    camera TEXT,
    lens TEXT
) STRICT;
CREATE INDEX exif_dates ON asset_exif(capture_date) WHERE capture_date IS NOT NULL;
CREATE INDEX exif_cameras ON asset_exif(camera) WHERE camera IS NOT NULL;
CREATE INDEX exif_lenses ON asset_exif(lens) WHERE lens IS NOT NULL;

INSERT INTO schema_migration(version) VALUES (6);
