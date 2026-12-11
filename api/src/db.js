const { Pool } = require('pg');

const pool = new Pool({
  connectionString: process.env.DATABASE_URL
});

async function initDb() {
  const query = `
    CREATE TABLE IF NOT EXISTS users (
      id SERIAL PRIMARY KEY,
      email VARCHAR(255) UNIQUE NOT NULL,
      password_hash VARCHAR(255) NOT NULL,
      display_name VARCHAR(20),
      created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
      updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
    );

    CREATE TABLE IF NOT EXISTS notes (
      id SERIAL PRIMARY KEY,
      user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      title VARCHAR(255) NOT NULL,
      content TEXT NOT NULL DEFAULT '',
      photo BYTEA,
      photo_mime_type VARCHAR(50),
      created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
      updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
    );

    ALTER TABLE users ADD COLUMN IF NOT EXISTS display_name VARCHAR(20);
    ALTER TABLE notes ADD COLUMN IF NOT EXISTS photo BYTEA;
    ALTER TABLE notes ADD COLUMN IF NOT EXISTS photo_mime_type VARCHAR(50);
  `;
  await pool.query(query);
  console.log('Database schema initialized (users and notes tables ready).');
}

// Fingerprint of pg_get_constraintdef(oid, false) after migration 002 on PostgreSQL 18.7.
const LOCATION_CHECK_SHA256 = '6d9bb8be87eee0c7b41db585becd50ed3cdb0b3fa67ab59a8b6ee32680cd2749';

class SchemaReadinessError extends Error {
  constructor(version) {
    super(`Required migration ${version} is missing, inconsistent or unreadable. Apply the migration manually or investigate the schema and permissions before starting the API.`);
  }
}

async function requirePhotoSchema() {
  try {
    const { rows: [schema] } = await pool.query(
      `SELECT to_regclass('schema_migrations') IS NOT NULL AS has_migrations,
              to_regclass('note_photos') IS NOT NULL AS has_photos`
    );
    if (schema.has_migrations && schema.has_photos) {
      const { rowCount } = await pool.query(
        'SELECT 1 FROM schema_migrations WHERE version = $1',
        ['001_note_photos']
      );
      if (rowCount === 1) {
        await pool.query('SELECT id, note_id, photo, mime_type, sort_order, created_at FROM note_photos LIMIT 0');
        return;
      }
    }
  } catch {
    // Driver errors can contain connection details or values from a row.
    throw new SchemaReadinessError('001_note_photos');
  }
  throw new SchemaReadinessError('001_note_photos');
}

async function requireLocationSchema() {
  try {
    const { rows: [schema] } = await pool.query(
      `SELECT EXISTS (
                SELECT 1 FROM pg_class WHERE oid = to_regclass('schema_migrations') AND relkind IN ('r', 'p')
              ) AS has_migrations,
              EXISTS (
                SELECT 1 FROM pg_class WHERE oid = to_regclass('notes') AND relkind IN ('r', 'p')
              ) AS has_notes`
    );
    if (!schema.has_migrations || !schema.has_notes) throw new SchemaReadinessError('002_note_location');

    const { rows: [readiness] } = await pool.query(
      `SELECT
         (SELECT count(*) = 2 AND count(DISTINCT version) = 2 FROM schema_migrations
          WHERE version IN ('001_note_photos', '002_note_location')) AS has_versions,
         (SELECT count(*) = 3 FROM pg_attribute
          WHERE attrelid = 'notes'::regclass
            AND attnum > 0 AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
            AND ((attname IN ('latitude', 'longitude') AND atttypid = 'double precision'::regtype)
              OR (attname = 'location_address' AND format_type(atttypid, atttypmod) = 'character varying(500)'))
         ) AS has_columns,
         EXISTS (
           SELECT 1 FROM pg_constraint
           WHERE conrelid = 'notes'::regclass AND conname = 'notes_location_check'
             AND contype = 'c' AND convalidated AND conenforced
             AND encode(sha256(convert_to(pg_get_constraintdef(oid, false), 'UTF8')), 'hex') = $1
         ) AS has_check`,
      [LOCATION_CHECK_SHA256]
    );
    if (!readiness.has_versions || !readiness.has_columns || !readiness.has_check) {
      throw new SchemaReadinessError('002_note_location');
    }
    await pool.query('SELECT latitude, longitude, location_address FROM notes LIMIT 0');
  } catch {
    throw new SchemaReadinessError('002_note_location');
  }
}

async function withTransaction(work) {
  const client = await pool.connect();
  let rollbackError;
  try {
    await client.query('BEGIN ISOLATION LEVEL READ COMMITTED');
    const result = await work(client);
    await client.query('COMMIT');
    return result;
  } catch (error) {
    try {
      await client.query('ROLLBACK');
    } catch (errorDuringRollback) {
      rollbackError = errorDuringRollback;
    }
    throw error;
  } finally {
    client.release(rollbackError);
  }
}

module.exports = {
  query: (text, params) => pool.query(text, params),
  initDb,
  requirePhotoSchema,
  requireLocationSchema,
  SchemaReadinessError,
  withTransaction
};
