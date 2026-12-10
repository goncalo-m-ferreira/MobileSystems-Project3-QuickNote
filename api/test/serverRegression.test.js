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

function launchServer() {
  const child = spawn(process.execPath, [join(__dirname, '../src/server.js')], {
    cwd: tempDirectory,
    env: {
      SystemRoot: process.env.SystemRoot,
      DATABASE_URL: databaseUrl,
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

async function request(path, { method = 'GET', token, data, photo } = {}) {
  const headers = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  if (data) headers['Content-Type'] = 'application/json';
  let body = data ? JSON.stringify(data) : undefined;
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

test('server exits before listening when the manual migration is missing', async () => {
  running = launchServer();
  const [code] = await running.closed;
  assert.equal(code, 1, running.output);
  assert.match(running.output, /Required migration 001_note_photos is missing/);
  assert.doesNotMatch(running.output, /QuickNote API running/);
  const { rows: [schema] } = await db.query(
    "SELECT to_regclass('note_photos') AS photos, to_regclass('schema_migrations') AS migrations"
  );
  assert.deepEqual(schema, { photos: null, migrations: null });
});

test('server starts after the manual migration and health is ready', async () => {
  await db.query(migration);
  await startServer();
  const health = await json('/health', 200);
  assert.equal(health.status, 'ok');
  await db.query(locationMigration);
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
