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

CREATE TEMP TABLE users_before AS TABLE users;
CREATE TEMP TABLE notes_before AS TABLE notes;

\ir ../migrations/001_note_photos.sql

DO $test$
BEGIN
  IF (SELECT jsonb_agg(to_jsonb(u) ORDER BY id) FROM users u)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(u) ORDER BY id) FROM users_before u)
     OR (SELECT jsonb_agg(to_jsonb(n) ORDER BY id) FROM notes n)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(n) ORDER BY id) FROM notes_before n) THEN
    RAISE EXCEPTION 'Migration changed legacy data';
  END IF;

  IF (SELECT count(*) FROM note_photos) <> 3 OR EXISTS (
    SELECT 1
    FROM notes_before n
    LEFT JOIN note_photos p ON p.note_id = n.id
    WHERE n.photo IS NOT NULL AND (
      p.photo IS DISTINCT FROM n.photo
      OR p.mime_type IS DISTINCT FROM n.photo_mime_type
      OR p.sort_order IS DISTINCT FROM 0
      OR p.created_at IS DISTINCT FROM COALESCE(n.updated_at, n.created_at, (
        SELECT applied_at FROM schema_migrations WHERE version = '001_note_photos'
      ))
    )
  ) THEN
    RAISE EXCEPTION 'Imported photos differ from the legacy data';
  END IF;
END;
$test$;

CREATE TEMP TABLE photos_before_retry AS TABLE note_photos;

\ir ../migrations/001_note_photos.sql

DO $test$
BEGIN
  IF (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM note_photos p)
     IS DISTINCT FROM (SELECT jsonb_agg(to_jsonb(p) ORDER BY id) FROM photos_before_retry p)
     OR (SELECT count(*) FROM schema_migrations WHERE version = '001_note_photos') <> 1 THEN
    RAISE EXCEPTION 'Repeated execution changed migration data';
  END IF;
END;
$test$;

INSERT INTO note_photos (note_id, photo, mime_type, sort_order)
VALUES (3, decode('cafe', 'hex'), 'image/jpeg', 1);

DELETE FROM note_photos WHERE note_id = 1;
DELETE FROM notes WHERE id = 3;

\ir ../migrations/001_note_photos.sql

DO $test$
BEGIN
  IF (SELECT count(*) FROM note_photos) <> 1 OR NOT EXISTS (
    SELECT 1 FROM note_photos WHERE note_id = 4
  ) THEN
    RAISE EXCEPTION 'Deleted photos were restored or note deletion failed to cascade';
  END IF;
END;
$test$;

\echo note_photos migration tests passed
