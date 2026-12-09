const assert = require('node:assert/strict');
const { once } = require('node:events');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { after, before, test } = require('node:test');
const express = require('express');
const jwt = require('jsonwebtoken');

const port = process.env.QUICKNOTE_TEST_PG_PORT;
if (!port || !/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
  throw new Error('Set QUICKNOTE_TEST_PG_PORT to the disposable PostgreSQL port.');
}

process.env.DATABASE_URL = `postgresql://postgres:quicknote_test@127.0.0.1:${port}/quicknote_photo_api_test`;
process.env.JWT_SECRET = 'quicknote-photo-test-signing-key';
const db = require('../src/db');
const noteRoutes = require('../src/routes/noteRoutes');
const errorHandler = require('../src/middlewares/errorHandler');

const ownerToken = jwt.sign({ userId: 1 }, process.env.JWT_SECRET, { expiresIn: '10m' });
const otherToken = jwt.sign({ userId: 2 }, process.env.JWT_SECRET, { expiresIn: '10m' });
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP2sAAAAASUVORK5CYII=', 'base64');
const jpeg = Buffer.from('/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAMCAgMCAgMDAwMEAwMEBQgFBQQEBQoHBwYIDAoMDAsKCwsNDhIQDQ4RDgsLEBYQERMUFRUVDA8XGBYUGBIUFRT/2wBDAQMEBAUEBQkFBQkUDQsNFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBT/wAARCAABAAEDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD896KKK/1TPhz/2Q==', 'base64');
const webp = Buffer.from('UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA', 'base64');
const unknownLegacyPhoto = Buffer.from([0, 1, 2]);
const largePhotoId = '9007199254740993';
let server;
let origin;

before(async () => {
  const { rows: [schema] } = await db.query("SELECT to_regclass('users') AS users");
  assert.equal(schema.users, null, 'Tests require an unused disposable database.');
  await db.initDb();
  await db.query(
    `INSERT INTO users (id, email, password_hash) VALUES
       (1, 'photo-owner@example.invalid', 'synthetic-hash'),
       (2, 'other-owner@example.invalid', 'synthetic-hash')`
  );
  await db.query(
    `INSERT INTO notes (id, user_id, title, photo) VALUES
       (1, 1, 'Migrated PNG', $1),
       (2, 1, 'Plural lifecycle', NULL),
       (3, 1, 'Legacy lifecycle', NULL),
       (4, 1, 'Concurrent uploads', NULL),
       (5, 2, 'Another owner', NULL),
       (6, 1, 'Validation', NULL),
       (7, 1, 'Concurrent legacy mutation', NULL),
       (8, 1, 'Unknown migrated format', $2),
       (9, 1, 'ID boundary', NULL)`,
    [png, unknownLegacyPhoto]
  );
  await db.query(readFileSync(join(__dirname, '../migrations/001_note_photos.sql'), 'utf8'));
  await db.query('ALTER TABLE note_photos ALTER COLUMN id RESTART WITH 9007199254740993');

  const app = express();
  app.use(express.json());
  app.use('/notes', noteRoutes);
  app.use(errorHandler);
  server = app.listen(0, '127.0.0.1');
  await once(server, 'listening');
  origin = `http://127.0.0.1:${server.address().port}`;
});

after(async () => {
  if (server) {
    await new Promise((resolve) => {
      server.close(resolve);
      server.closeAllConnections();
    });
  }
});

function formFor(bytes, mimeType, field = 'photo') {
  const form = new FormData();
  form.append(field, new Blob([bytes], { type: mimeType }), 'fixture');
  return form;
}

function request(path, { method = 'GET', token = ownerToken, body, headers = {} } = {}) {
  if (token) headers = { ...headers, Authorization: `Bearer ${token}` };
  return fetch(`${origin}/notes/${path}`, { method, headers, body });
}

async function expectJson(response, status) {
  const body = await response.json();
  assert.equal(response.status, status, JSON.stringify(body));
  if (status >= 400) assert.equal(typeof body.error, 'string');
  return body;
}

async function expectPhoto(response, mimeType, bytes) {
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), mimeType);
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), bytes);
}

test('plural routes upload each supported format and preserve BIGINT IDs and order', async () => {
  assert.deepEqual(await expectJson(await request('2/photos'), 200), { photos: [] });
  const fixtures = [[png, 'image/png'], [jpeg, 'image/jpeg'], [webp, 'image/webp']];
  const uploaded = [];
  for (const [bytes, mime] of fixtures) {
    const response = await request('2/photos', { method: 'POST', body: formFor(bytes, mime) });
    const { photo } = await expectJson(response, 201);
    assert.equal(response.headers.get('location'), `/notes/2/photos/${photo.id}`);
    assert.equal(photo.mime_type, mime);
    assert.equal(photo.note_id, 2);
    assert.equal(typeof photo.created_at, 'string');
    assert.equal(Object.hasOwn(photo, 'photo'), false);
    await expectPhoto(await request(`2/photos/${photo.id}`), mime, bytes);
    uploaded.push(photo);
  }
  assert.equal(uploaded[0].id, largePhotoId);
  assert.deepEqual(uploaded.map(({ sort_order }) => sort_order), [0, 1, 2]);
  assert.deepEqual(await expectJson(await request('2/photos'), 200), { photos: uploaded });
  assert.equal((await expectJson(await request(`2/photos/${uploaded[1].id}`, { method: 'DELETE' }), 200)).message,
    'Photo deleted successfully.');
  await expectJson(await request(`2/photos/${uploaded[1].id}`), 404);
  assert.deepEqual((await expectJson(await request('2/photos'), 200)).photos, [uploaded[0], uploaded[2]]);
});

test('photo routes keep authentication and conceal cross-user, cross-note and missing resources', async () => {
  for (const [path, method] of [
    ['2/photos', 'GET'], ['2/photos', 'POST'], [`2/photos/${largePhotoId}`, 'GET'],
    [`2/photos/${largePhotoId}`, 'DELETE'], ['2/photo', 'PUT'], ['2/photo', 'GET'], ['2/photo', 'DELETE']
  ]) {
    await expectJson(await request(path, { method, token: null }), 401);
    await expectJson(await request(path, { method, token: 'invalid' }), 403);
    await expectJson(await request(path, { method, token: otherToken }), 404);
  }
  for (const [path, method] of [
    ['9999/photos', 'GET'], ['9999/photos', 'POST'], [`9999/photos/${largePhotoId}`, 'GET'],
    [`9999/photos/${largePhotoId}`, 'DELETE'], [`5/photos/${largePhotoId}`, 'GET'],
    [`6/photos/${largePhotoId}`, 'DELETE'], [`6/photos/${largePhotoId}`, 'GET'],
    ['2/photos/9223372036854775807', 'GET'], ['2/photos/9223372036854775807', 'DELETE']
  ]) {
    await expectJson(await request(path, { method }), 404);
  }

  await expectPhoto(await request(`2/photos/${largePhotoId}`), 'image/png', png);
});

test('validates decimal IDs against PostgreSQL integer ranges', async () => {
  for (const value of ['0', '-1', '01', '1e2', '1.0', 'abc', '1%0A', '2147483648']) {
    await expectJson(await request(`${value}/photos`), 400);
    await expectJson(await request(`${value}/photo`, { method: 'DELETE' }), 400);
  }
  for (const value of ['0', '-1', '01', '1e2', '1.0', 'abc', '1%0A', '9223372036854775808']) {
    await expectJson(await request(`9/photos/${value}`), 400);
    await expectJson(await request(`9/photos/${value}`, { method: 'DELETE' }), 400);
  }
  await expectJson(await request('2147483647/photos'), 404);
});

test('rejects missing, invalid, unsupported, multiple and oversized uploads', async () => {
  await expectJson(await request('6/photos', { method: 'POST' }), 400);
  const twoFiles = formFor(png, 'image/png');
  twoFiles.append('photo', new Blob([png], { type: 'image/png' }), 'second.png');
  for (const body of [
    formFor(png, 'image/png', 'image'),
    formFor(Buffer.alloc(0), 'image/png'),
    formFor(Buffer.from('GIF89a'), 'image/gif'),
    formFor(Buffer.from('not an image'), 'image/png'),
    formFor(png.subarray(0, 8), 'image/png'),
    formFor(jpeg.subarray(0, jpeg.length - 2), 'image/jpeg'),
    formFor(png, 'image/jpeg'),
    twoFiles
  ]) {
    await expectJson(await request('6/photos', { method: 'POST', body }), 400);
  }
  await expectJson(await request('6/photos', {
    method: 'POST', headers: { 'Content-Type': 'multipart/form-data' }, body: 'missing boundary'
  }), 400);
  for (const extraBytes of [1, 1024]) {
    await expectJson(await request('6/photos', {
      method: 'POST', body: formFor(Buffer.alloc(5 * 1024 * 1024 + extraBytes), 'image/png')
    }), 413);
  }

  // APP segments allow an exact-size JPEG without changing the image data.
  const segments = [];
  for (let remaining = 5 * 1024 * 1024 - jpeg.length; remaining > 0;) {
    const size = Math.min(remaining, 65537);
    const segment = Buffer.alloc(size);
    segment.writeUInt16BE(0xffef);
    segment.writeUInt16BE(size - 2, 2);
    segments.push(segment);
    remaining -= size;
  }
  const exactLimit = Buffer.concat([jpeg.subarray(0, 2), ...segments, jpeg.subarray(2)]);
  assert.equal(exactLimit.length, 5 * 1024 * 1024);
  assert.deepEqual(await expectJson(await request('6/photos'), 200), { photos: [] });
  await expectJson(await request('6/photos', { method: 'POST', body: formFor(exactLimit, 'image/jpeg') }), 201);
});

test('preserves migrated bytes and handles legacy records without usable MIME data', async () => {
  const { photos } = await expectJson(await request('1/photos'), 200);
  assert.equal(photos.length, 1);
  assert.equal(photos[0].mime_type, null);
  assert.equal(photos[0].sort_order, 0);
  await expectPhoto(await request(`1/photos/${photos[0].id}`), 'image/png', png);
  await expectPhoto(await request('1/photo'), 'image/png', png);
  await expectPhoto(await request('8/photo'), 'application/octet-stream', unknownLegacyPhoto);

  const added = await expectJson(await request('1/photos', { method: 'POST', body: formFor(webp, 'image/webp') }), 201);
  await expectJson(await request(`1/photos/${added.photo.id}`, { method: 'DELETE' }), 200);
  assert.deepEqual(await expectJson(await request('1/photos'), 200), { photos });
  await expectPhoto(await request('1/photo'), 'image/png', png);
});

test('singular routes create, replace in place, remove and protect attachments', async () => {
  await expectJson(await request('3/photo'), 404);
  const success = { message: 'Photo uploaded successfully.' };
  const uploadLegacy = (bytes, mime) => request('3/photo', { method: 'PUT', body: formFor(bytes, mime) });
  assert.deepEqual(await expectJson(await uploadLegacy(png, 'image/png'), 200), success);
  const { photos: [first] } = await expectJson(await request('3/photos'), 200);

  assert.deepEqual(await expectJson(await uploadLegacy(jpeg, 'image/jpeg'), 200), success);
  const { photos: [replacement] } = await expectJson(await request('3/photos'), 200);
  assert.deepEqual(replacement, { ...first, mime_type: 'image/jpeg' });
  await expectPhoto(await request('3/photo'), 'image/jpeg', jpeg);

  const { photo: second } = await expectJson(
    await request('3/photos', { method: 'POST', body: formFor(webp, 'image/webp') }), 201
  );
  await expectJson(await uploadLegacy(png, 'image/png'), 409);
  await expectJson(await request('3/photo', { method: 'DELETE' }), 409);
  await expectPhoto(await request('3/photo'), 'image/jpeg', jpeg);
  assert.deepEqual((await expectJson(await request('3/photos'), 200)).photos, [replacement, second]);

  await expectJson(await request(`3/photos/${first.id}`, { method: 'DELETE' }), 200);
  await expectPhoto(await request('3/photo'), 'image/webp', webp);
  const deleted = { message: 'Photo deleted successfully.' };
  assert.deepEqual(await expectJson(await request('3/photo', { method: 'DELETE' }), 200), deleted);
  assert.deepEqual(await expectJson(await request('3/photo', { method: 'DELETE' }), 200), deleted);
  assert.deepEqual(await expectJson(await request('3/photos'), 200), { photos: [] });

  await expectJson(await request('1/photo', { method: 'DELETE' }), 200);
  await expectJson(await request('1/photo'), 404);
  const { rows: [legacy] } = await db.query('SELECT photo FROM notes WHERE id = $1', [1]);
  assert.deepEqual(legacy.photo, png);
});

test('concurrent uploads honor the cap and allocate ordered unique positions', async () => {
  const responses = await Promise.all(Array.from({ length: 16 }, () => request('4/photos', {
    method: 'POST', body: formFor(png, 'image/png')
  })));
  const statuses = responses.map(({ status }) => status);
  assert.deepEqual(statuses.sort(), [...Array(10).fill(201), ...Array(6).fill(409)]);
  for (const response of responses) {
    const body = await response.json();
    if (response.status === 409) assert.match(body.error, /at most 10 photos/);
  }
  const { photos } = await expectJson(await request('4/photos'), 200);
  assert.deepEqual(photos.map(({ sort_order }) => sort_order), Array.from({ length: 10 }, (_, index) => index));
  assert.equal(new Set(photos.map(({ id }) => id)).size, 10);
});

test('a concurrent legacy delete and plural upload serialize on the same note', async () => {
  const { photo: first } = await expectJson(
    await request('7/photos', { method: 'POST', body: formFor(png, 'image/png') }), 201
  );
  const [legacyDelete, upload] = await Promise.all([
    request('7/photo', { method: 'DELETE' }),
    request('7/photos', { method: 'POST', body: formFor(jpeg, 'image/jpeg') })
  ]);

  const { photo: added } = await expectJson(upload, 201);
  assert.ok([200, 409].includes(legacyDelete.status));
  await legacyDelete.json();
  const { photos } = await expectJson(await request('7/photos'), 200);
  assert.deepEqual(photos, legacyDelete.status === 200 ? [added] : [first, added]);
  await expectPhoto(await request(`7/photos/${added.id}`), 'image/jpeg', jpeg);
});
