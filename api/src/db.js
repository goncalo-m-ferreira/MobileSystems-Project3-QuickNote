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

async function requirePhotoSchema() {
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
  throw new Error('Required migration 001_note_photos is missing. Apply it manually before starting the API.');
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
  withTransaction
};
