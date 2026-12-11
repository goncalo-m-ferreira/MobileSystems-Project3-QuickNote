\set ON_ERROR_STOP on

-- Run in a new disposable database. These fixtures mirror the legacy schema.
CREATE TABLE users (
  id SERIAL PRIMARY KEY,
  email VARCHAR(255) UNIQUE NOT NULL,
  password_hash VARCHAR(255) NOT NULL,
  display_name VARCHAR(20),
  created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE notes (
  id SERIAL PRIMARY KEY,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  title VARCHAR(255) NOT NULL,
  content TEXT NOT NULL DEFAULT '',
  photo BYTEA,
  photo_mime_type VARCHAR(50),
  created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO users (id, email, password_hash, display_name, created_at, updated_at)
VALUES
  (1, 'one@example.invalid', 'synthetic-hash', 'One', '2025-01-01 UTC', '2025-01-02 UTC'),
  (2, 'two@example.invalid', 'synthetic-hash', NULL, '2025-02-01 UTC', NULL);

INSERT INTO notes (id, user_id, title, content, photo, photo_mime_type, created_at, updated_at)
VALUES
  (1, 1, 'With photo', 'Test content', decode('00ff805c', 'hex'), 'image/png', '2025-02-01 UTC', '2025-02-02 UTC'),
  (2, 1, 'Without photo', '', NULL, 'image/png', '2025-03-01 UTC', '2025-03-02 UTC'),
  (3, 2, 'Without MIME type', '', decode('ff0001', 'hex'), NULL, '2025-04-01 UTC', NULL),
  (4, 2, 'Without timestamps', '', decode('abcd', 'hex'), 'image/webp', NULL, NULL);

-- Expected migration failures run in a separate psql session against this disposable database.
\echo Expecting migration 002 to reject the missing prerequisite
\! psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d quicknote_location_migration_test -f ../migrations/002_note_location.sql # Expected SQL failure
SELECT :SHELL_EXIT_CODE = 3 AS rejected \gset
\if :rejected
\else
DO $$ BEGIN RAISE EXCEPTION 'Migration 002 did not reject the missing prerequisite'; END $$;
\endif

DO $test$
BEGIN
  IF to_regclass('schema_migrations') IS NOT NULL OR EXISTS (
    SELECT 1 FROM pg_attribute WHERE attrelid = 'notes'::regclass
      AND NOT attisdropped AND attname IN ('latitude', 'longitude', 'location_address')
  ) THEN
    RAISE EXCEPTION 'Missing prerequisite left schema changes';
  END IF;
END;
$test$;

\ir ../migrations/001_note_photos.sql

INSERT INTO note_photos (id, note_id, photo, mime_type, sort_order, created_at)
VALUES (100, 1, decode('cafe0000ff', 'hex'), 'image/jpeg', 1, '2025-03-01 UTC');

CREATE TEMP TABLE users_before AS TABLE users;
CREATE TEMP TABLE notes_before AS TABLE notes;
CREATE TEMP TABLE photos_before AS TABLE note_photos;

-- Force a failure after the new columns are added, before recording the migration.
ALTER TABLE notes ADD CONSTRAINT notes_location_check CHECK (true);
\echo Expecting a duplicate constraint error and rollback
\! psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d quicknote_location_migration_test -f ../migrations/002_note_location.sql # Expected SQL failure
SELECT :SHELL_EXIT_CODE = 3 AS rejected \gset
\if :rejected
\else
DO $$ BEGIN RAISE EXCEPTION 'Migration 002 did not reject the conflicting constraint'; END $$;
\endif

DO $test$
BEGIN
  IF EXISTS (SELECT 1 FROM schema_migrations WHERE version = '002_note_location')
     OR EXISTS (
       SELECT 1 FROM pg_attribute WHERE attrelid = 'notes'::regclass
         AND NOT attisdropped AND attname IN ('latitude', 'longitude', 'location_address')
     ) THEN
    RAISE EXCEPTION 'Failed migration did not roll back its changes';
  END IF;
END;
$test$;
ALTER TABLE notes DROP CONSTRAINT notes_location_check;

\ir ../migrations/002_note_location.sql

DO $test$
BEGIN
  IF (SELECT jsonb_agg(to_jsonb(u) ORDER BY id) FROM users u)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(u) ORDER BY id) FROM users_before u)
     OR (SELECT jsonb_agg(to_jsonb(n) - ARRAY['latitude', 'longitude', 'location_address'] ORDER BY id) FROM notes n)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(n) ORDER BY id) FROM notes_before n)
     OR (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM note_photos p)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM photos_before p) THEN
    RAISE EXCEPTION 'Migration changed existing users, notes or photos';
  END IF;
  IF EXISTS (SELECT 1 FROM notes WHERE latitude IS NOT NULL OR longitude IS NOT NULL OR location_address IS NOT NULL)
     OR (SELECT array_agg(version ORDER BY version) FROM schema_migrations)
        IS DISTINCT FROM ARRAY['001_note_photos', '002_note_location'] THEN
    RAISE EXCEPTION 'Expected NULL locations and two migration records';
  END IF;
END;
$test$;

INSERT INTO notes (id, user_id, title, latitude, longitude, location_address) VALUES
  (5, 1, 'Positive and negative', 38.7223, -9.1393, 'Praça do Comércio, Lisboa'),
  (6, 2, 'Zero', 0, 0, NULL),
  (7, 2, 'Lower boundaries', -90, -180, NULL),
  (8, 2, 'Upper boundaries', 90, 180, repeat('a', 500));

UPDATE notes SET latitude = -33.8688, longitude = 151.2093, location_address = '東京都'
WHERE id = 5;

UPDATE notes SET latitude = NULL, longitude = NULL, location_address = NULL WHERE id = 6;

DO $test$
DECLARE
  invalid RECORD;
  saved_note JSONB;
  rejected_constraint TEXT;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM notes WHERE id = 5 AND latitude = -33.8688
                 AND longitude = 151.2093 AND location_address = '東京都')
     OR NOT EXISTS (SELECT 1 FROM notes WHERE id = 6 AND latitude IS NULL
                    AND longitude IS NULL AND location_address IS NULL) THEN
    RAISE EXCEPTION 'Replacing or removing a location did not persist';
  END IF;

  SELECT to_jsonb(n) INTO saved_note FROM notes n WHERE id = 5;
  FOR invalid IN
    SELECT * FROM (VALUES
      ('latitude too high', 90.01::DOUBLE PRECISION, 0::DOUBLE PRECISION, NULL::TEXT),
      ('latitude too low', -90.01, 0, NULL),
      ('longitude too high', 0, 180.01, NULL),
      ('longitude too low', 0, -180.01, NULL),
      ('missing longitude', 0, NULL, NULL),
      ('missing latitude', NULL, 0, NULL),
      ('partial pair with address', 0, NULL, 'Somewhere'),
      ('address without coordinates', NULL, NULL, 'Somewhere'),
      ('empty address', 0, 0, ''),
      ('whitespace-only address', 0, 0, E' \t\n\r '),
      ('Unicode whitespace', 0, 0, U&'\00A0\2003\3000'),
      ('NaN latitude', 'NaN', 0, NULL),
      ('NaN longitude', 0, 'NaN', NULL),
      ('infinite latitude', 'Infinity', 0, NULL),
      ('infinite longitude', 0, '-Infinity', NULL),
      ('oversized address', 0, 0, repeat('é', 501))
    ) AS cases(label, latitude, longitude, address)
  LOOP
    BEGIN
      UPDATE notes SET latitude = invalid.latitude, longitude = invalid.longitude,
                       location_address = invalid.address, title = 'Should roll back'
      WHERE id = 5;
      RAISE EXCEPTION 'Accepted invalid location: %', invalid.label;
    EXCEPTION
      WHEN check_violation THEN
        GET STACKED DIAGNOSTICS rejected_constraint = CONSTRAINT_NAME;
        IF rejected_constraint <> 'notes_location_check' OR invalid.label = 'oversized address' THEN
          RAISE EXCEPTION 'Unexpected constraint failure for %', invalid.label;
        END IF;
      WHEN string_data_right_truncation THEN
        IF invalid.label <> 'oversized address' THEN
          RAISE;
        END IF;
    END;
    IF (SELECT to_jsonb(n) FROM notes n WHERE id = 5) IS DISTINCT FROM saved_note THEN
      RAISE EXCEPTION 'Rejected update changed the note: %', invalid.label;
    END IF;
  END LOOP;
END;
$test$;

CREATE TEMP TABLE notes_before_retry AS TABLE notes;
CREATE TEMP TABLE migrations_before_retry AS TABLE schema_migrations;

\ir ../migrations/002_note_location.sql

DO $test$
BEGIN
  IF (SELECT jsonb_agg(to_jsonb(n) ORDER BY id) FROM notes n)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(n) ORDER BY id) FROM notes_before_retry n)
     OR (SELECT jsonb_agg(to_jsonb(m) ORDER BY version) FROM schema_migrations m)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(m) ORDER BY version) FROM migrations_before_retry m)
     OR (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM note_photos p)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM photos_before p) THEN
    RAISE EXCEPTION 'Rerunning migration 002 changed notes, migration records or photos';
  END IF;
END;
$test$;

DELETE FROM notes WHERE id = 1;
DELETE FROM users WHERE id = 2;

DO $test$
BEGIN
  IF EXISTS (SELECT 1 FROM notes WHERE id = 1 OR user_id = 2)
     OR EXISTS (SELECT 1 FROM note_photos WHERE note_id IN (1, 3, 4))
     OR NOT EXISTS (SELECT 1 FROM notes WHERE id = 5) THEN
    RAISE EXCEPTION 'Existing cascading deletes failed';
  END IF;
END;
$test$;

\echo note_location migration tests passed
