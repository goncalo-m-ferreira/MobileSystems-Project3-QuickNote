const assert = require('node:assert/strict');
const { once } = require('node:events');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { after, before, test } = require('node:test');
const { setTimeout: delay } = require('node:timers/promises');
const express = require('express');
const jwt = require('jsonwebtoken');

const port = process.env.QUICKNOTE_TEST_PG_PORT;
if (!port || !/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
  throw new Error('Set QUICKNOTE_TEST_PG_PORT to the disposable PostgreSQL port.');
}

process.env.DATABASE_URL = 'postgresql://postgres:quicknote_test@127.0.0.1:' + port + '/quicknote_location_api_test';
process.env.JWT_SECRET = 'quicknote-location-route-test-signing-key';
const db = require('../src/db');
const noteRoutes = require('../src/routes/noteRoutes');
const errorHandler = require('../src/middlewares/errorHandler');
const { png, jpeg } = require('./fixtures/photos');

const ownerToken = jwt.sign({ userId: 1 }, process.env.JWT_SECRET, { expiresIn: '10m' });
const otherToken = jwt.sign({ userId: 2 }, process.env.JWT_SECRET, { expiresIn: '10m' });
const expiredToken = jwt.sign({ userId: 1 }, process.env.JWT_SECRET, { expiresIn: -1 });
const warsaw = { latitude: 52.2297, longitude: 21.0122, address: 'Warsaw, Poland' };
const text = { title: 'Synthetic note', content: 'Synthetic content' };
const notFound = { error: 'Note not found.' };
let server;
let origin;
let migratedId;

before(async () => {
  const { rows: [schema] } = await db.query("SELECT to_regclass('users') AS users");
  assert.equal(schema.users, null, 'Tests require an unused disposable database.');
  await db.initDb();
  await db.query(
    "INSERT INTO users (id, email, password_hash) VALUES (1, 'owner@example.invalid', 'synthetic-hash'), " +
    "(2, 'other@example.invalid', 'synthetic-hash')"
  );
  const { rows: [legacy] } = await db.query(
    "INSERT INTO notes (user_id, title, photo, photo_mime_type) VALUES (1, 'Migrated note', $1, 'image/png') RETURNING id",
    [png]
  );
  migratedId = legacy.id;
  for (const migration of ['001_note_photos.sql', '002_note_location.sql']) {
    await db.query(readFileSync(join(__dirname, '../migrations', migration), 'utf8'));
  }

  const app = express();
  app.use(express.json());
  app.use('/notes', noteRoutes);
  app.use(errorHandler);
  server = app.listen(0, '127.0.0.1');
  await once(server, 'listening');
  origin = 'http://127.0.0.1:' + server.address().port + '/notes';
});

after(async () => {
  if (server) {
    await new Promise((resolve) => {
      server.close(resolve);
      server.closeAllConnections();
    });
  }
});

function request(path = '', { method = 'GET', token = ownerToken, data, raw, photo } = {}) {
  const headers = token ? { Authorization: 'Bearer ' + token } : {};
  let body;
  if (raw !== undefined || data !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = raw ?? JSON.stringify(data);
  } else if (photo) {
    body = new FormData();
    body.append('photo', new Blob([photo.bytes], { type: photo.mime }), 'synthetic-photo');
  }
  return fetch(origin + path, { method, headers, body });
}

async function expectJson(path, status, options) {
  const response = await request(path, options);
  const body = await response.json();
  assert.equal(response.status, status);
  if (status >= 400) {
    assert.deepEqual(Object.keys(body), ['error']);
    assert.equal(typeof body.error, 'string');
  }
  return body;
}

async function create(data = text, token = ownerToken) {
  const result = await expectJson('', 201, { method: 'POST', token, data });
  assert.deepEqual(Object.keys(result).sort(), ['message', 'note']);
  assert.equal(result.message, 'Note created successfully.');
  return result.note;
}

async function update(id, data) {
  const result = await expectJson('/' + id, 200, { method: 'PUT', data });
  assert.deepEqual(Object.keys(result).sort(), ['message', 'note']);
  assert.equal(result.message, 'Note updated successfully.');
  return result.note;
}

async function expectPhoto(path, mime, bytes) {
  const response = await request(path);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), mime);
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), bytes);
}

function checkNote(note, location) {
  assert.deepEqual(Object.keys(note).sort(), ['content', 'created_at', 'id', 'location', 'title', 'updated_at', 'user_id']);
  assert.equal(typeof note.id, 'number');
  assert.equal(note.user_id, 1);
  assert.equal(typeof note.title, 'string');
  assert.equal(typeof note.content, 'string');
  assert.ok(Number.isFinite(Date.parse(note.created_at)) && Number.isFinite(Date.parse(note.updated_at)));
  assert.deepEqual(note.location, location);
}

test('creates and reads nested locations while preserving note envelopes and fields', async () => {
  checkNote((await expectJson('/' + migratedId, 200)).note, null);
  const cases = [
    [text, null],
    [{ ...text, location: null }, null],
    [{ ...text, location: warsaw }, warsaw],
    [{ ...text, location: { latitude: 0, longitude: 0 } }, { latitude: 0, longitude: 0, address: null }],
    [{ ...text, location: { latitude: -90, longitude: 180, address: 'Praça do Comércio, Lisboa' } },
      { latitude: -90, longitude: 180, address: 'Praça do Comércio, Lisboa' }],
    [{ ...text, location: { latitude: 90, longitude: -180, address: '𠮷'.repeat(500), unused: 'ignored' } },
      { latitude: 90, longitude: -180, address: '𠮷'.repeat(500) }]
  ];
  const created = [];
  for (const [data, location] of cases) {
    const note = await create(data);
    checkNote(note, location);
    const single = await expectJson('/' + note.id, 200);
    assert.deepEqual(single, { note });
    created.push(note);
  }
  const list = await expectJson('', 200);
  assert.deepEqual(Object.keys(list), ['notes']);
  for (const note of created) assert.deepEqual(list.notes.find(({ id }) => id === note.id), note);
});

test('adds, replaces, preserves and removes locations in full note updates', async () => {
  const note = await create();
  const added = await update(note.id, { title: ' Added ', content: ' Located ', location: warsaw });
  checkNote(added, warsaw);
  assert.equal(added.title, 'Added');
  assert.equal(added.content, 'Located');
  assert.deepEqual((await expectJson('/' + note.id, 200)).note, added);

  const replaced = { latitude: -23.55, longitude: -46.63, address: 'São Paulo' };
  const replacedNote = await update(note.id, { ...text, location: replaced });
  assert.deepEqual(replacedNote.location, replaced);
  const oldClient = await update(note.id, { title: 'Legacy client', content: 'Text edit' });
  assert.deepEqual(oldClient.location, replaced);
  assert.equal(oldClient.content, 'Text edit');
  const withoutAddress = await update(note.id, { ...text, location: { latitude: 0, longitude: 1 } });
  assert.deepEqual(withoutAddress.location, { latitude: 0, longitude: 1, address: null });
  const removed = await update(note.id, { ...text, location: null });
  checkNote(removed, null);
  assert.deepEqual((await expectJson('/' + note.id, 200)).note, removed);
});

test('invalid location inputs return 400 without creating or changing notes', async () => {
  const note = await create({ ...text, location: warsaw });
  const path = '/' + note.id;
  const before = await expectJson('', 200);
  const cases = [
    [{}, /Latitude/], [{ latitude: 0 }, /Longitude/], [{ longitude: 0 }, /Latitude/],
    [{ ...warsaw, latitude: '52.2297' }, /Latitude/], [{ ...warsaw, longitude: true }, /Longitude/],
    [{ ...warsaw, latitude: -91 }, /Latitude/], [{ ...warsaw, longitude: 181 }, /Longitude/],
    [[], /Location/], [false, /Location/], ['invalid', /Location/], [1, /Location/],
    ...['', ' \t\u00A0\u2003\u3000', '𠮷'.repeat(501), 'invalid\0address', '\uD800', '\uDC00']
      .map((address) => [{ ...warsaw, address }, /Address/])
  ];
  for (const [location, message] of cases) {
    for (const [target, method] of [['', 'POST'], [path, 'PUT']]) {
      const result = await expectJson(target, 400, { method, data: { ...text, title: 'Do not persist', location } });
      assert.match(result.error, message);
    }
  }

  for (const [numeric, message] of [['1e309', /Latitude/], ['-1e309', /Latitude/], ['NaN', /Malformed JSON/]]) {
    const raw = '{"title":"Do not persist","content":"No write","location":{"latitude":' + numeric + ',"longitude":0}}';
    for (const [target, method] of [['', 'POST'], [path, 'PUT']]) {
      assert.match((await expectJson(target, 400, { method, raw })).error, message);
    }
  }
  assert.deepEqual((await expectJson(path, 200)).note, note);
  assert.deepEqual(await expectJson('', 200), before);
});

test('missing or malformed request bodies and invalid note text return 400', async () => {
  const note = await create({ ...text, location: warsaw });
  const path = '/' + note.id;
  const before = await expectJson('', 200);
  const cases = [
    [{}, /title is required/],
    [{ data: [] }, /title is required/],
    [{ raw: 'null' }, /Malformed JSON/],
    [{ raw: '{"title":' }, /Malformed JSON/],
    [{ data: { content: 'text', location: warsaw } }, /title is required/],
    [{ data: { title: 123, content: 'text' } }, /title is required/],
    [{ data: { ...text, title: '   ' } }, /title is required/],
    [{ data: { ...text, title: 'x'.repeat(256) } }, /255 characters/],
    [{ data: { title: 'text', location: null } }, /content is required/],
    [{ data: { ...text, content: true } }, /content is required/],
    [{ data: { ...text, content: '   ' } }, /content is required/]
  ];
  for (const [options, expected] of cases) {
    for (const [target, method] of [['', 'POST'], [path, 'PUT']]) {
      const result = await expectJson(target, 400, { method, ...options });
      assert.match(result.error, expected);
    }
  }
  assert.deepEqual((await expectJson(path, 200)).note, note);
  assert.deepEqual(await expectJson('', 200), before);
});

test('authenticates requests and preserves cross-owner note and photo behaviour', async () => {
  const note = await create({ ...text, location: warsaw });
  const path = '/' + note.id;
  const other = await create({ ...text, location: warsaw }, otherToken);
  for (const [token, status] of [[null, 401], ['invalid-jwt', 403], [expiredToken, 403]]) {
    await expectJson('', status, { token });
    await expectJson('', status, { method: 'POST', token, data: text });
    for (const method of ['GET', 'PUT', 'DELETE']) {
      await expectJson(path, status, { method, token, ...(method === 'PUT' ? { data: text } : {}) });
    }
  }
  await expectJson(path, 403, { token: otherToken });
  await expectJson(path, 403, { method: 'PUT', token: otherToken, data: { ...text, location: null } });
  await expectJson(path, 403, { method: 'DELETE', token: otherToken });
  await expectJson(path + '/photos', 404, { token: otherToken });
  assert.deepEqual((await expectJson(path, 200)).note, note);
  const ownerList = (await expectJson('', 200)).notes;
  assert.ok(ownerList.some(({ id }) => id === note.id));
  assert.ok(ownerList.every(({ user_id }) => user_id === 1));
  assert.deepEqual((await expectJson('', 200, { token: otherToken })).notes, [other]);
});

test('rejects invalid IDs and accepts the exact signed INTEGER upper bound', async () => {
  const invalid = ['/0', '/-1', '/01', '/1.0', '/1e0', '/1%20', '/1%0A', '/1%0D%0A', '/2147483648'];
  for (const method of ['GET', 'PUT', 'DELETE']) {
    const options = { method, ...(method === 'PUT' ? { data: text } : {}) };
    for (const path of invalid) {
      assert.deepEqual(await expectJson(path, 400, options), { error: 'Invalid note ID format or range.' });
    }
    assert.deepEqual(await expectJson('/2147483647', 404, options), notFound);
    assert.deepEqual(await expectJson('/999999', 404, options), notFound);
  }
});

test('concurrent old-client updates preserve a new location', async () => {
  const note = await create();
  const [located, edited] = await Promise.all([
    update(note.id, { title: 'Location write', content: 'Location content', location: warsaw }),
    update(note.id, { title: 'Text write', content: 'Text content' })
  ]);
  assert.deepEqual(located.location, warsaw);
  const finalNote = (await expectJson('/' + note.id, 200)).note;
  assert.deepEqual(finalNote.location, warsaw);
  assert.ok([located, edited].some(({ title, content }) => finalNote.title === title && finalNote.content === content));
});

test('location and photo mutations preserve each other and note deletion cascades', async () => {
  const path = '/' + migratedId;
  const original = await expectJson(path + '/photos', 200);
  const [migrated] = original.photos;
  await update(migratedId, { ...text, location: warsaw });
  assert.deepEqual(await expectJson(path + '/photos', 200), original);
  await expectPhoto(path + '/photo', 'image/png', png);
  await expectPhoto(path + '/photos/' + migrated.id, 'image/png', png);

  const { photo: added } = await expectJson(path + '/photos', 201, {
    method: 'POST', photo: { bytes: jpeg, mime: 'image/jpeg' }
  });
  assert.deepEqual((await expectJson(path, 200)).note.location, warsaw);
  const replacement = { latitude: -1, longitude: 2, address: null };
  await update(migratedId, { ...text, location: replacement });
  assert.deepEqual(await expectJson(path + '/photos', 200), { photos: [migrated, added] });
  await expectPhoto(path + '/photos/' + added.id, 'image/jpeg', jpeg);
  await expectJson(path + '/photos/' + added.id, 200, { method: 'DELETE' });
  assert.deepEqual((await expectJson(path, 200)).note.location, replacement);
  assert.deepEqual(await expectJson(path + '/photos', 200), original);

  await expectJson(path + '/photo', 200, { method: 'PUT', photo: { bytes: jpeg, mime: 'image/jpeg' } });
  const { photos } = await expectJson(path + '/photos', 200);
  assert.equal(photos[0].id, migrated.id);
  assert.equal(photos[0].sort_order, migrated.sort_order);
  await expectPhoto(path + '/photo', 'image/jpeg', jpeg);
  assert.deepEqual((await expectJson(path, 200)).note.location, replacement);
  await expectJson(path + '/photo', 200, { method: 'DELETE' });
  assert.deepEqual((await expectJson(path, 200)).note.location, replacement);
  assert.deepEqual(await expectJson(path + '/photos', 200), { photos: [] });

  await expectJson(path + '/photos', 201, { method: 'POST', photo: { bytes: png, mime: 'image/png' } });
  assert.deepEqual(await expectJson(path, 200, { method: 'DELETE' }), { message: 'Note deleted successfully.' });
  await expectJson(path + '/photos', 404);
  assert.equal((await db.query('SELECT 1 FROM note_photos WHERE note_id = $1', [migratedId])).rowCount, 0);
});

test('returns 404 when a note is deleted between its ownership check and its write', async () => {
  for (const method of ['PUT', 'DELETE']) {
    const note = await create({ ...text, location: warsaw });
    const path = '/' + note.id;
    let pending;
    await db.withTransaction(async (client) => {
      await client.query('DELETE FROM notes WHERE id = $1', [note.id]);
      pending = request(path, { method, ...(method === 'PUT' ? { data: text } : {}) });
      const sql = method === 'PUT' ? 'UPDATE notes%' : 'DELETE FROM notes%';
      for (let attempt = 0; attempt < 100; attempt++) {
        const { rowCount } = await db.query(
          "SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE $1",
          [sql]
        );
        if (rowCount > 0) return;
        await delay(20);
      }
      assert.fail('The ownership check did not reach a blocked note write.');
    });
    const response = await pending;
    assert.equal(response.status, 404);
    assert.deepEqual(await response.json(), notFound);
  }
});

test('unexpected database failures remain generic 500 responses', async () => {
  const note = await create({ ...text, location: warsaw });
  // A test-only constraint simulates a database failure after location validation.
  await db.query("ALTER TABLE notes ADD CONSTRAINT test_disallow_title CHECK (title <> 'Synthetic database failure')");
  try {
    assert.deepEqual(await expectJson('/' + note.id, 500, {
      method: 'PUT', data: { ...text, title: 'Synthetic database failure', location: null }
    }), { error: 'Internal server error updating note.' });
    assert.deepEqual((await expectJson('/' + note.id, 200)).note, note);
  } finally {
    await db.query('ALTER TABLE notes DROP CONSTRAINT test_disallow_title');
  }
});
