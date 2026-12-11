BEGIN ISOLATION LEVEL READ COMMITTED;

SELECT pg_advisory_xact_lock(68472391);

DO $migration$
BEGIN
  IF to_regclass('schema_migrations') IS NULL OR to_regclass('note_photos') IS NULL THEN
    RAISE EXCEPTION 'Required migration 001_note_photos is missing or incomplete';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM schema_migrations WHERE version = '001_note_photos') THEN
    RAISE EXCEPTION 'Required migration 001_note_photos is not recorded';
  END IF;

  IF EXISTS (SELECT 1 FROM schema_migrations WHERE version = '002_note_location') THEN
    IF (SELECT count(*) FROM pg_attribute
        WHERE attrelid = 'notes'::regclass
          AND attnum > 0 AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
          AND ((attname IN ('latitude', 'longitude') AND atttypid = 'double precision'::regtype)
            OR (attname = 'location_address' AND format_type(atttypid, atttypmod) = 'character varying(500)'))) <> 3
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                      WHERE conrelid = 'notes'::regclass AND conname = 'notes_location_check'
                        AND contype = 'c' AND convalidated) THEN
      RAISE EXCEPTION 'Recorded migration 002_note_location has an inconsistent schema';
    END IF;
    RETURN;
  END IF;

  ALTER TABLE notes
    ADD COLUMN latitude DOUBLE PRECISION,
    ADD COLUMN longitude DOUBLE PRECISION,
    ADD COLUMN location_address VARCHAR(500);

  -- Explicit NULL checks reject partial pairs. The inclusive ranges reject NaN and infinity.
  ALTER TABLE notes ADD CONSTRAINT notes_location_check CHECK (
    (latitude IS NULL AND longitude IS NULL AND location_address IS NULL)
    OR (
      latitude IS NOT NULL AND longitude IS NOT NULL
      AND latitude BETWEEN -90 AND 90
      AND longitude BETWEEN -180 AND 180
      -- Trim Unicode whitespace for validation while preserving the original address.
      AND (location_address IS NULL OR btrim(location_address,
        U&'\0009\000A\000B\000C\000D\0020\0085\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000'
      ) <> '')
    )
  );

  INSERT INTO schema_migrations (version) VALUES ('002_note_location');
END;
$migration$;

COMMIT;
