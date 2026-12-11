const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { readFileSync } = require('node:fs');
const { mkdtemp, rm } = require('node:fs/promises');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { after, before, test } = require('node:test');
const { setTimeout: delay } = require('node:timers/promises');
const bcrypt = require('bcryptjs');
const { png, jpeg, webp } = require('./fixtures/photos');

const port = process.env.QUICKNOTE_TEST_PG_PORT;
if (!port || !/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
  throw new Error('Set QUICKNOTE_TEST_PG_PORT to the disposable PostgreSQL port.');
}

const databaseUrl = `postgresql://postgres:quicknote_test@127.0.0.1:${port}/quicknote_server_test`;
process.env.DATABASE_URL = databaseUrl;
const db = require('../src/db');
const migration = readFileSync(join(__dirname, '../migrations/001_note_photos.sql'), 'utf8');
const locationMigration = readFileSync(join(__dirname, '../migrations/002_note_location.sql'), 'utf8');
const owner = { email: 'legacy-owner@example.invalid', password: 'synthetic-password' };
const other = { email: 'new-user@example.invalid', password: 'synthetic-password' };
let tempDirectory;
let running;
let origin;
let ownerToken;
let otherToken;
let migratedNoteId;

before(async () => {
  tempDirectory = await mkdtemp(join(tmpdir(), 'quicknote-server-test-'));
  const { rows: [schema] } = await db.query("SELECT to_regclass('users') AS users");
  assert.equal(schema.users, null, 'Tests require an unused disposable database.');
  await db.initDb();
  const { rows: [user] } = await db.query(
    'INSERT INTO users (email, password_hash) VALUES ($1, $2) RETURNING id',
    [owner.email, await bcrypt.hash(owner.password, 4)]
  );
  const { rows: [note] } = await db.query(
    `INSERT INTO notes (user_id, title, content, photo, photo_mime_type)
     VALUES ($1, 'Migrated note', 'Synthetic content', $2, 'image/png') RETURNING id`,
    [user.id, png]
  );
  migratedNoteId = note.id;
});

after(async () => {
  await stopServer();
  if (tempDirectory) await rm(tempDirectory, { recursive: true, force: true });
});

function launchServer(connectionString = databaseUrl) {
  const child = spawn(process.execPath, [join(__dirname, '../src/server.js')], {
    cwd: tempDirectory,
    env: {
      SystemRoot: process.env.SystemRoot,
      DATABASE_URL: connectionString,
      JWT_SECRET: 'quicknote-server-regression-test-key',
      PORT: '0',
      QUICKNOTE_BIND_HOST: '127.0.0.1',
      NODE_ENV: 'test'
    },
    stdio: ['ignore', 'pipe', 'pipe']
  });
  const server = { child, output: '', closed: once(child, 'close') };
  child.stdout.on('data', (data) => { server.output += data.toString(); });
  child.stderr.on('data', (data) => { server.output += data.toString(); });
  return server;
}

async function startServer() {
  running = launchServer();
  for (let attempt = 0; attempt < 100; attempt++) {
    const match = running.output.match(/QuickNote API running on port (\d+)/);
    if (match) {
      origin = `http://127.0.0.1:${match[1]}`;
      return;
    }
    if (running.child.exitCode !== null) break;
    await delay(50);
  }
  assert.fail(`Server did not start. ${running.output}`);
}

async function stopServer() {
  if (!running) return;
  if (running.child.exitCode === null) running.child.kill();
  await running.closed;
  running = undefined;
}

async function request(path, { method = 'GET', token, data, raw, photo } = {}) {
  const headers = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  if (data || raw !== undefined) headers['Content-Type'] = 'application/json';
  let body = raw ?? (data ? JSON.stringify(data) : undefined);
  if (photo) {
    body = new FormData();
    body.append('photo', new Blob([photo.bytes], { type: photo.mime }), 'synthetic-photo');
  }
  return fetch(`${origin}${path}`, { method, headers, body });
}

async function json(path, status, options) {
  const response = await request(path, options);
  const body = await response.json();
  assert.equal(response.status, status, `${path} ${JSON.stringify(body)}`);
  return body;
}

async function expectPhoto(path, bytes, mime) {
  const response = await request(path, { token: ownerToken });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), mime);
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), bytes);
}

async function createNote(title) {
  const { note } = await json('/notes', 201, {
    method: 'POST', token: ownerToken, data: { title, content: 'Synthetic note content' }
  });
  return `/notes/${note.id}`;
}

async function addPhoto(path, bytes, mime) {
  const { photo } = await json(`${path}/photos`, 201, {
    method: 'POST', token: ownerToken, photo: { bytes, mime }
  });
  return photo;
}

async function expectStartupFailure(version, connectionString = databaseUrl) {
  const failed = launchServer(connectionString);
  const timeout = setTimeout(() => failed.child.kill(), 10_000);
  try {
    const [code] = await failed.closed;
    assert.equal(code, 1, failed.output);
    assert.ok(failed.output.includes('Required migration ' + version + ' is missing, inconsistent or unreadable.'));
    assert.match(failed.output, /Apply the migration manually or investigate the schema and permissions/);
    assert.doesNotMatch(failed.output, /QuickNote API running|Database schema initialized|quicknote_test@/);
  } finally {
    clearTimeout(timeout);
  }
}

async function locationSchema() {
  const { rows: [schema] } = await db.query(
    `SELECT
       (SELECT array_agg(version ORDER BY version) FROM schema_migrations) AS versions,
       (SELECT jsonb_agg(a ORDER BY a.attname) FROM pg_attribute a
        WHERE a.attrelid = 'notes'::regclass
          AND a.attname IN ('latitude', 'longitude', 'location_address') AND NOT a.attisdropped) AS columns,
       (SELECT pg_get_constraintdef(oid, false) FROM pg_constraint
        WHERE conrelid = 'notes'::regclass AND conname = 'notes_location_check') AS constraint_definition`
  );
  return schema;
}

test('server exits before listening when migration 001 is missing', async () => {
  await expectStartupFailure('001_note_photos');
  const { rows: [schema] } = await db.query(
    "SELECT to_regclass('note_photos') AS photos, to_regclass('schema_migrations') AS migrations"
  );
  assert.deepEqual(schema, { photos: null, migrations: null });
});

test('server exits before listening when only migration 001 is applied', async () => {
  await db.query(migration);
  const before = await locationSchema();
  assert.deepEqual(before, { versions: ['001_note_photos'], columns: null, constraint_definition: null });
  await expectStartupFailure('002_note_location');
  assert.deepEqual(await locationSchema(), before);
  await db.query(locationMigration);
});

test('server requires the location migration record even when the schema matches', async () => {
  const { rows: [record] } = await db.query(
    "DELETE FROM schema_migrations WHERE version = '002_note_location' RETURNING applied_at"
  );
  try {
    const before = await locationSchema();
    assert.deepEqual(before.versions, ['001_note_photos']);
    await expectStartupFailure('002_note_location');
    assert.deepEqual(await locationSchema(), before);
  } finally {
    await db.query("INSERT INTO schema_migrations (version, applied_at) VALUES ('002_note_location', $1)", [record.applied_at]);
  }
});

test('server requires the notes table without recreating it', async () => {
  await db.query('ALTER TABLE notes RENAME TO notes_startup_fixture');
  try {
    await expectStartupFailure('002_note_location');
    const { rows: [schema] } = await db.query("SELECT to_regclass('notes') AS notes");
    assert.equal(schema.notes, null);
  } finally {
    await db.query('ALTER TABLE notes_startup_fixture RENAME TO notes');
  }
});

test('server rejects a view masquerading as the migration tracking table', async () => {
  await db.query(`
    ALTER TABLE schema_migrations RENAME TO schema_migrations_startup_fixture;
    CREATE VIEW schema_migrations AS SELECT * FROM schema_migrations_startup_fixture
  `);
  try {
    await expectStartupFailure('002_note_location');
    const { rows: [schema] } = await db.query("SELECT relkind FROM pg_class WHERE oid = 'schema_migrations'::regclass");
    assert.equal(schema.relkind, 'v');
  } finally {
    await db.query('DROP VIEW schema_migrations; ALTER TABLE schema_migrations_startup_fixture RENAME TO schema_migrations');
  }
});

const schemaConflicts = [
  ['a missing location column', 'ALTER TABLE notes DROP COLUMN longitude'],
  ['an incorrect location column type', 'ALTER TABLE notes ALTER COLUMN location_address TYPE VARCHAR(499)'],
  ['a non-nullable location column', 'ALTER TABLE notes ALTER COLUMN latitude SET NOT NULL'],
  ['an unexpected location column default', 'ALTER TABLE notes ALTER COLUMN longitude SET DEFAULT 0'],
  ['a missing location constraint', 'ALTER TABLE notes DROP CONSTRAINT notes_location_check'],
  ['an unvalidated location constraint', (definition) =>
    'ALTER TABLE notes DROP CONSTRAINT notes_location_check; ' +
    'ALTER TABLE notes ADD CONSTRAINT notes_location_check ' + definition + ' NOT VALID'],
  ['a non-enforced location constraint', (definition) =>
    'ALTER TABLE notes DROP CONSTRAINT notes_location_check; ' +
    'ALTER TABLE notes ADD CONSTRAINT notes_location_check ' + definition + ' NOT ENFORCED'],
  ['a permissive constraint under the expected name',
    'ALTER TABLE notes DROP CONSTRAINT notes_location_check; ' +
    'ALTER TABLE notes ADD CONSTRAINT notes_location_check CHECK (true)']
];

for (const [label, change] of schemaConflicts) {
  test('server rejects ' + label + ' without repairing the schema', async () => {
    const correct = await locationSchema();
    // Only the NOT NULL case needs populated rows during the schema change.
    if (label === 'a non-nullable location column') {
      await db.query('UPDATE notes SET latitude = 0, longitude = 0');
    }
    await db.query(typeof change === 'function' ? change(correct.constraint_definition) : change);
    try {
      const altered = await locationSchema();
      assert.notDeepEqual(altered, correct);
      assert.deepEqual(altered.versions, correct.versions);
      await expectStartupFailure('002_note_location');
      assert.deepEqual(await locationSchema(), altered);
    } finally {
      await db.query(`
        ALTER TABLE notes DROP CONSTRAINT IF EXISTS notes_location_check,
          DROP COLUMN IF EXISTS latitude, DROP COLUMN IF EXISTS longitude, DROP COLUMN IF EXISTS location_address;
        DELETE FROM schema_migrations WHERE version = '002_note_location'
      `);
      await db.query(locationMigration);
    }
  });
}

test('server rejects a role that cannot read all location columns', async () => {
  await db.query(`
    CREATE ROLE quicknote_schema_reader LOGIN PASSWORD 'quicknote_test';
    GRANT USAGE ON SCHEMA public TO quicknote_schema_reader;
    GRANT SELECT ON schema_migrations, note_photos TO quicknote_schema_reader;
    GRANT SELECT (latitude, longitude) ON notes TO quicknote_schema_reader
  `);
  try {
    const before = await locationSchema();
    const readerUrl = databaseUrl.replace('postgres:', 'quicknote_schema_reader:');
    await expectStartupFailure('002_note_location', readerUrl);
    assert.deepEqual(await locationSchema(), before);
  } finally {
    await db.query('DROP OWNED BY quicknote_schema_reader; DROP ROLE quicknote_schema_reader');
  }
});

test('server starts after both manual migrations and health is ready', async () => {
  const schema = await locationSchema();
  assert.deepEqual(schema.versions, ['001_note_photos', '002_note_location']);
  await startServer();
  const health = await json('/health', 200);
  assert.equal(health.status, 'ok');
  assert.equal(health.service, 'QuickNote API');
  assert.ok(Number.isFinite(Date.parse(health.timestamp)));
});

test('accounts can register, log in, authenticate with JWT and update profiles', async () => {
  const registered = await json('/auth/register', 201, { method: 'POST', data: other });
  assert.equal(registered.user.email, other.email);
  otherToken = registered.token;
  const loggedIn = await json('/auth/login', 200, { method: 'POST', data: owner });
  assert.equal(loggedIn.user.email, owner.email);
  ownerToken = loggedIn.token;
  await json('/auth/login', 401, { method: 'POST', data: { ...owner, password: 'invalid-password' } });
  await json('/users/me', 401);
  await json('/users/me', 403, { token: 'invalid-jwt' });
  assert.equal((await json('/users/me', 200, { token: ownerToken })).user.id, loggedIn.user.id);
  const profile = await json('/users/me', 200, {
    method: 'PATCH', token: ownerToken, data: { displayName: 'Synthetic Owner' }
  });
  assert.equal(profile.user.displayName, 'Synthetic Owner');
  assert.equal((await json('/users/me', 200, { token: ownerToken })).user.displayName, 'Synthetic Owner');
  assert.equal((await json('/users/me', 200, { token: otherToken })).user.displayName, null);
});

test('note CRUD, singular photo lifecycle and plural photo routes work on the real server', async () => {
  const path = await createNote('Original title');
  const note = (await json(path, 200, { token: ownerToken })).note;
  assert.equal(note.title, 'Original title');
  assert.equal(note.location, null);
  const edited = await json(path, 200, {
    method: 'PUT', token: ownerToken,
    data: { title: 'Edited title', content: 'Edited content', location: { latitude: 0, longitude: 0 } }
  });
  assert.equal(edited.note.title, 'Edited title');
  const location = { latitude: 0, longitude: 0, address: null };
  assert.deepEqual(edited.note.location, location);
  const updated = (await json(path, 200, { token: ownerToken })).note;
  assert.equal(updated.content, 'Edited content');
  assert.deepEqual(updated.location, location);
  const textOnly = await json(path, 200, {
    method: 'PUT', token: ownerToken, data: { title: 'Old client', content: 'Text-only edit' }
  });
  assert.equal(textOnly.note.content, 'Text-only edit');
  assert.deepEqual(textOnly.note.location, location);
  assert.ok((await json('/notes', 200, { token: ownerToken })).notes.some(({ id }) => id === note.id));
  await json(path, 403, { token: otherToken });

  assert.deepEqual(await json(`${path}/photo`, 200, {
    method: 'PUT', token: ownerToken, photo: { bytes: jpeg, mime: 'image/jpeg' }
  }), { message: 'Photo uploaded successfully.' });
  await expectPhoto(`${path}/photo`, jpeg, 'image/jpeg');
  assert.deepEqual(await json(`${path}/photo`, 200, {
    method: 'DELETE', token: ownerToken
  }), { message: 'Photo deleted successfully.' });
  await json(`${path}/photo`, 404, { token: ownerToken });

  const first = await addPhoto(path, png, 'image/png');
  const second = await addPhoto(path, webp, 'image/webp');
  assert.deepEqual((await json(`${path}/photos`, 200, { token: ownerToken })).photos, [first, second]);
  await expectPhoto(`${path}/photos/${first.id}`, png, 'image/png');
  await expectPhoto(`${path}/photos/${second.id}`, webp, 'image/webp');
  await json(`${path}/photos`, 404, { token: otherToken });
  await json(`${path}/photos/${first.id}`, 404, { method: 'DELETE', token: otherToken });
  await json(`${path}/photos/${first.id}`, 200, { method: 'DELETE', token: ownerToken });
  await json(`${path}/photos/${first.id}`, 404, { token: ownerToken });

  await json(path, 200, { method: 'DELETE', token: ownerToken });
  await json(path, 404, { token: ownerToken });
  await json(`${path}/photos/${second.id}`, 404, { token: ownerToken });
  const { rowCount } = await db.query('SELECT 1 FROM note_photos WHERE note_id = $1', [note.id]);
  assert.equal(rowCount, 0);
});

test('concurrent legacy and plural requests leave only the serialized outcomes', async () => {
  const path = await createNote('Concurrent note');
  const first = await addPhoto(path, png, 'image/png');
  const [legacyDelete, added] = await Promise.all([
    request(`${path}/photo`, { method: 'DELETE', token: ownerToken }),
    addPhoto(path, jpeg, 'image/jpeg')
  ]);
  assert.ok([200, 409].includes(legacyDelete.status));
  await legacyDelete.json();
  const { photos } = await json(`${path}/photos`, 200, { token: ownerToken });
  assert.deepEqual(photos, legacyDelete.status === 200 ? [added] : [first, added]);
  await expectPhoto(`${path}/photos/${added.id}`, jpeg, 'image/jpeg');
});

test('request and database failures keep location values private and roll back writes', async () => {
  const path = await createNote('Privacy fixture');
  const address = 'Synthetic row address sentinel';
  const submittedAddress = 'Synthetic submitted address sentinel';
  const location = { latitude: 38.876543, longitude: -9.123456, address };
  const saved = await json(path, 200, {
    method: 'PUT', token: ownerToken, data: { title: 'Private row', content: 'Private fixture text', location }
  });
  const retained = await addPhoto(path, png, 'image/png');
  const before = (await json(path, 200, { token: ownerToken })).note;
  assert.deepEqual(before.location, saved.note.location);
  const logStart = running.output.length;
  const rawBodySentinel = 'Synthetic raw request sentinel';

  assert.deepEqual(await json('/notes', 400, {
    method: 'POST', token: ownerToken, raw: '{"title":"' + rawBodySentinel
  }), { error: 'Malformed JSON payload in request body.' });
  assert.deepEqual(await json('/notes', 413, {
    method: 'POST', token: ownerToken, data: { title: rawBodySentinel, content: 'x'.repeat(110_000) }
  }), { error: 'Request body is too large.' });
  assert.deepEqual(await json('/notes/%ZZ' + encodeURIComponent(rawBodySentinel), 400, { token: ownerToken }),
    { error: 'Malformed URL parameter.' });
  await json(path, 400, {
    method: 'PUT', token: ownerToken, data: { title: 'Private row', content: 'Synthetic', location: { latitude: 0 } }
  });

  // Existing rows can remain, but any write touching the fixture now fails.
  await db.query("ALTER TABLE notes ADD CONSTRAINT test_private_row CHECK (title <> 'Private row') NOT VALID");
  try {
    const rejectedLocation = { latitude: 51.123456, longitude: -0.654321, address: submittedAddress };
    assert.deepEqual(await json(path, 500, {
      method: 'PUT', token: ownerToken, data: { title: 'Private row', content: 'Submitted private text', location: rejectedLocation }
    }), { error: 'Internal server error updating note.' });
    assert.deepEqual(await json(path + '/photos', 500, {
      method: 'POST', token: ownerToken, photo: { bytes: jpeg, mime: 'image/jpeg' }
    }), { error: 'Internal server error handling note photo.' });
    assert.deepEqual(await json(path + '/photos/' + retained.id, 500, {
      method: 'DELETE', token: ownerToken
    }), { error: 'Internal server error handling note photo.' });
    assert.deepEqual((await json(path, 200, { token: ownerToken })).note, before);
    assert.deepEqual((await json(path + '/photos', 200, { token: ownerToken })).photos, [retained]);
    await expectPhoto(path + '/photos/' + retained.id, png, 'image/png');

    const expectedLogs = ['Error updating note.', 'Error handling note photo.'];
    for (let attempt = 0; attempt < 40; attempt++) {
      if (expectedLogs.every((message) => running.output.slice(logStart).includes(message))) break;
      await delay(25);
    }
    const errorLogs = running.output.slice(logStart);
    for (const message of expectedLogs) assert.ok(errorLogs.includes(message));
    for (const secret of [address, submittedAddress, rawBodySentinel, '38.876543', '-9.123456',
      '51.123456', '-0.654321', 'Private fixture text', 'Submitted private text', ownerToken, databaseUrl]) {
      assert.ok(!errorLogs.includes(secret), 'Private data appeared in server logs.');
    }
  } finally {
    await db.query('ALTER TABLE notes DROP CONSTRAINT test_private_row');
  }
});

test('restart preserves a saved location and new attachments without restoring a deleted photo', async () => {
  const path = `/notes/${migratedNoteId}`;
  await expectPhoto(`${path}/photo`, png, 'image/png');
  const { photos: [migrated] } = await json(`${path}/photos`, 200, { token: ownerToken });
  await expectPhoto(`${path}/photos/${migrated.id}`, png, 'image/png');
  await json(`${path}/photos/${migrated.id}`, 200, { method: 'DELETE', token: ownerToken });
  const kept = await addPhoto(path, jpeg, 'image/jpeg');
  const location = { latitude: 38.7223, longitude: -9.1393, address: 'Praça do Comércio, Lisboa' };
  const saved = await json(path, 200, {
    method: 'PUT', token: ownerToken, data: { title: 'Located note', content: 'Saved before restart', location }
  });
  assert.deepEqual(saved.note.location, location);
  await stopServer();
  await startServer();
  assert.equal((await json('/health', 200)).status, 'ok');
  assert.deepEqual((await json(path, 200, { token: ownerToken })).note, saved.note);
  assert.deepEqual((await json(`${path}/photos`, 200, { token: ownerToken })).photos, [kept]);
  await json(`${path}/photos/${migrated.id}`, 404, { token: ownerToken });
  await expectPhoto(`${path}/photo`, jpeg, 'image/jpeg');
  const { rows: [legacy] } = await db.query('SELECT photo FROM notes WHERE id = $1', [migratedNoteId]);
  assert.deepEqual(legacy.photo, png);
});
