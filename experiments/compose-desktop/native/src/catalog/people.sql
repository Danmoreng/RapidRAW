CREATE TABLE IF NOT EXISTS people.settings (
    profile TEXT PRIMARY KEY,
    paused INTEGER NOT NULL DEFAULT 0
) STRICT;
CREATE TABLE IF NOT EXISTS people.scan (
    asset INTEGER PRIMARY KEY,
    fingerprint BLOB NOT NULL,
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'done', 'failed')),
    error TEXT
) STRICT;
CREATE INDEX IF NOT EXISTS people.scan_state ON scan(state, asset);
CREATE TABLE IF NOT EXISTS people.person (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT,
    canonical TEXT UNIQUE
) STRICT;
CREATE TABLE IF NOT EXISTS people.face (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    asset INTEGER NOT NULL REFERENCES scan(asset) ON DELETE CASCADE,
    person INTEGER NOT NULL REFERENCES person(id),
    confirmed INTEGER NOT NULL DEFAULT 0,
    x REAL NOT NULL, y REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL,
    vector BLOB NOT NULL CHECK(length(vector) = 512),
    UNIQUE (asset, person)
) STRICT;
CREATE INDEX IF NOT EXISTS people.members ON face(person, confirmed DESC, id, asset);
CREATE TABLE IF NOT EXISTS people.portrait (
    face INTEGER PRIMARY KEY REFERENCES face(id) ON DELETE CASCADE,
    jpeg BLOB NOT NULL
) STRICT;
CREATE TABLE IF NOT EXISTS people.rejected (
    face INTEGER NOT NULL REFERENCES face(id) ON DELETE CASCADE,
    person INTEGER NOT NULL REFERENCES person(id) ON DELETE CASCADE,
    PRIMARY KEY (face, person)
) STRICT;
