ALTER TABLE asset_exif ADD COLUMN aperture REAL CHECK (aperture > 0);
ALTER TABLE asset_exif ADD COLUMN exposure_time REAL CHECK (exposure_time > 0);
ALTER TABLE asset_exif ADD COLUMN iso INTEGER CHECK (iso > 0);
ALTER TABLE asset_exif ADD COLUMN focal_length REAL CHECK (focal_length > 0);
ALTER TABLE asset_exif ADD COLUMN capture_values_read INTEGER NOT NULL DEFAULT 0 CHECK (capture_values_read IN (0, 1));

INSERT INTO schema_migration(version) VALUES (9);
