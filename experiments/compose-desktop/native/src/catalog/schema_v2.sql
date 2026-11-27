ALTER TABLE asset ADD COLUMN filename_folded TEXT NOT NULL DEFAULT '';
ALTER TABLE asset ADD COLUMN available INTEGER NOT NULL DEFAULT 1 CHECK (available IN (0, 1));
ALTER TABLE variant ADD COLUMN deleted_at INTEGER;

INSERT INTO schema_migration(version) VALUES (2);
