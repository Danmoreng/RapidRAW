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
CREATE TABLE IF NOT EXISTS people.visibility (
    face INTEGER PRIMARY KEY REFERENCES face(id) ON DELETE CASCADE,
    decision TEXT NOT NULL CHECK(decision IN ('manual', 'automatic', 'restored'))
) STRICT;
CREATE VIEW IF NOT EXISTS people.visible AS
    SELECT f.* FROM face f WHERE NOT EXISTS(
        SELECT 1 FROM visibility v WHERE v.face=f.id AND v.decision!='restored'
    );
CREATE TABLE IF NOT EXISTS people.group_cover (
    person INTEGER PRIMARY KEY REFERENCES person(id) ON DELETE CASCADE,
    face INTEGER NOT NULL REFERENCES face(id) ON DELETE CASCADE
) STRICT;
CREATE VIEW IF NOT EXISTS people.group_summary AS
    SELECT f.person, count(*) AS photos, sum(f.confirmed) AS confirmed,
           COALESCE(min(f.id) FILTER (WHERE f.confirmed), min(f.id) FILTER (WHERE c.face=f.id), min(f.id)) AS cover
    FROM visible f LEFT JOIN group_cover c ON c.person=f.person
    GROUP BY f.person;
CREATE TABLE IF NOT EXISTS people.appearance (
    face INTEGER PRIMARY KEY REFERENCES face(id) ON DELETE CASCADE,
    pixels BLOB NOT NULL CHECK(length(pixels) = 432)
) STRICT;
CREATE TABLE IF NOT EXISTS people.review (
    face INTEGER PRIMARY KEY REFERENCES face(id) ON DELETE CASCADE,
    person INTEGER NOT NULL REFERENCES person(id) ON DELETE CASCADE,
    uncertain INTEGER NOT NULL
) STRICT;
CREATE TABLE IF NOT EXISTS people.recheck (
    id INTEGER PRIMARY KEY CHECK(id=1),
    cursor INTEGER NOT NULL
) STRICT;
