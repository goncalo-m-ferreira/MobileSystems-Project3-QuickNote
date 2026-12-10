const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { before, test } = require('node:test');

// Use a fresh Docker PostgreSQL database named quicknote_photo_model_test with
// password quicknote_test. Publish port 5432 to a random port on 127.0.0.1 and
// set QUICKNOTE_TEST_PG_PORT to that port before running node --test on this file.
const port = process.env.QUICKNOTE_TEST_PG_PORT;
if (!port || !/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
  throw new Error('Set QUICKNOTE_TEST_PG_PORT to the disposable PostgreSQL port.');
}

process.env.DATABASE_URL = `postgresql://postgres:quicknote_test@127.0.0.1:${port}/quicknote_photo_model_test`;
const db = require('../src/db');
const photos = require('../src/models/notePhotoModel');

const ownerId = 1;
const otherUserId = 2;
const migratedNoteId = 1;
const writableNoteId = 2;
const concurrentNoteId = 3;
const missingNoteId = 9999;
const largePhotoId = '9007199254740993';
const missingPhotoId = '9223372036854775807';
const oldTimestamp = new Date('2025-01-02T00:00:00.000Z');
const originalPhoto = Buffer.from([0, 255, 128, 92]);
const newPhoto = Buffer.from([127, 0, 253]);

before(async () => {
  const { rows: [schema] } = await db.query("SELECT to_regclass('users') AS users");
  assert.equal(schema.users, null, 'Tests require an unused disposable database.');

  await db.initDb();
  await db.query(
    'INSERT INTO users (id, email, password_hash) VALUES ($1, $2, $3), ($4, $5, $3)',
    [ownerId, 'owner@example.invalid', 'synthetic-hash', otherUserId, 'other@example.invalid']
  );
  await db.query(
    `INSERT INTO notes (id, user_id, title, photo, photo_mime_type, updated_at)
     VALUES ($1, $4, 'Migrated attachment', $5, 'image/png', $6),
            ($2, $4, 'Writable note', NULL, NULL, $6),
            ($3, $4, 'Concurrent uploads', NULL, NULL, $6)`,
    [migratedNoteId, writableNoteId, concurrentNoteId, ownerId, originalPhoto, oldTimestamp]
  );
  await db.query(readFileSync(join(__dirname, '../migrations/001_note_photos.sql'), 'utf8'));
  await db.query('ALTER TABLE note_photos ALTER COLUMN id RESTART WITH 9007199254740993');
});

async function updatedAt(noteId) {
  const { rows: [note] } = await db.query('SELECT updated_at FROM notes WHERE id = $1', [noteId]);
  return note.updated_at;
}

test('migrated photos retain their data and position alongside new attachments', async () => {
  const [migrated] = await photos.listByNote(migratedNoteId, ownerId);
  assert.equal(migrated.sort_order, 0);
  assert.equal(migrated.mime_type, 'image/png');
  assert.deepEqual(migrated.created_at, oldTimestamp);

  const first = await photos.add(migratedNoteId, ownerId, newPhoto, 'image/webp');
  assert.equal(first.id, largePhotoId);
  const second = await photos.add(migratedNoteId, ownerId, Buffer.from([1]), 'image/jpeg');
  const list = await photos.listByNote(migratedNoteId, ownerId);
  assert.deepEqual(list.map(({ id }) => id), [migrated.id, first.id, second.id]);
  assert.deepEqual(list.map(({ sort_order }) => sort_order), [0, 1, 2]);
  assert.ok(list.every((metadata) => !Object.hasOwn(metadata, 'photo')));
  assert.equal(await photos.countByNote(migratedNoteId, ownerId), 3);
  assert.deepEqual(
    await photos.findById(migratedNoteId, ownerId, migrated.id),
    { ...migrated, photo: originalPhoto }
  );
  assert.deepEqual(
    await photos.findById(migratedNoteId, ownerId, first.id),
    { ...first, photo: newPhoto }
  );
  await assert.rejects(photos.findById(migratedNoteId, ownerId, Number(first.id)), TypeError);

  assert.deepEqual(await photos.delete(migratedNoteId, ownerId, first.id), { id: first.id });
  assert.equal(await photos.findById(migratedNoteId, ownerId, first.id), null);
  const afterGap = await photos.add(migratedNoteId, ownerId, newPhoto, 'image/png');
  assert.deepEqual(await photos.listByNote(migratedNoteId, ownerId), [migrated, second, afterGap]);
  assert.equal(afterGap.sort_order, 3);

  const { rows: [legacy] } = await db.query('SELECT photo, photo_mime_type FROM notes WHERE id = $1', [migratedNoteId]);
  assert.deepEqual(legacy, { photo: originalPhoto, photo_mime_type: 'image/png' });
});

test('rejects access across owners, across notes, and for missing rows', async () => {
  const [photo] = await photos.listByNote(migratedNoteId, ownerId);
  assert.equal(await photos.countByNote(writableNoteId, ownerId), 0);
  for (const [noteId, userId] of [[migratedNoteId, otherUserId], [missingNoteId, ownerId]]) {
    assert.deepEqual(await photos.listByNote(noteId, userId), []);
    assert.equal(await photos.countByNote(noteId, userId), null);
    assert.equal(await photos.findById(noteId, userId, photo.id), null);
    assert.equal(await photos.add(noteId, userId, newPhoto, 'image/png'), null);
    assert.equal(await photos.delete(noteId, userId, photo.id), null);
  }
  assert.equal(await photos.findById(writableNoteId, ownerId, photo.id), null);
  assert.equal(await photos.delete(writableNoteId, ownerId, photo.id), null);
  assert.equal(await photos.findById(migratedNoteId, ownerId, missingPhotoId), null);
  assert.equal(await photos.delete(migratedNoteId, ownerId, missingPhotoId), null);
  assert.deepEqual(await updatedAt(writableNoteId), oldTimestamp);
  assert.equal(await photos.countByNote(migratedNoteId, ownerId), 3);
});

test('touches the parent only after successful mutations and rolls back failed writes', async () => {
  const added = await photos.add(writableNoteId, ownerId, newPhoto, null);
  assert.equal(added.mime_type, null);
  assert.ok((await updatedAt(writableNoteId)) > oldTimestamp);

  await db.query('UPDATE notes SET updated_at = $1 WHERE id = $2', [oldTimestamp, writableNoteId]);
  await db.query(
    `ALTER TABLE notes ADD CONSTRAINT test_reject_touch
     CHECK (id <> 2 OR updated_at = '2025-01-02T00:00:00Z'::timestamptz)`
  );
  try {
    await assert.rejects(photos.add(writableNoteId, ownerId, newPhoto, null), { code: '23514' });
    await assert.rejects(photos.delete(writableNoteId, ownerId, added.id), { code: '23514' });
    assert.equal(await photos.countByNote(writableNoteId, ownerId), 1);
    assert.ok(await photos.findById(writableNoteId, ownerId, added.id));
    assert.deepEqual(await updatedAt(writableNoteId), oldTimestamp);
  } finally {
    await db.query('ALTER TABLE notes DROP CONSTRAINT test_reject_touch');
  }

  assert.deepEqual(await photos.delete(writableNoteId, ownerId, added.id), { id: added.id });
  const afterDelete = await updatedAt(writableNoteId);
  assert.ok(afterDelete > oldTimestamp);
  assert.equal(await photos.delete(writableNoteId, ownerId, added.id), null);
  assert.deepEqual(await updatedAt(writableNoteId), afterDelete);
});

test('concurrent adds allocate unique positions and admit only ten photos', async () => {
  const attempts = await Promise.allSettled(
    Array.from({ length: 16 }, () => photos.add(concurrentNoteId, ownerId, newPhoto, 'image/png'))
  );
  const added = attempts.filter(({ status }) => status === 'fulfilled');
  const rejected = attempts.filter(({ status }) => status === 'rejected');
  assert.equal(added.length, 10);
  assert.equal(rejected.length, 6);
  assert.ok(rejected.every(({ reason }) => reason.code === 'NOTE_PHOTO_LIMIT_REACHED'));

  const list = await photos.listByNote(concurrentNoteId, ownerId);
  assert.deepEqual(list.map(({ sort_order }) => sort_order), Array.from({ length: 10 }, (_, index) => index));
  assert.equal(new Set(list.map(({ id }) => id)).size, 10);
  assert.equal(await photos.countByNote(concurrentNoteId, ownerId), 10);

  const fullTimestamp = await updatedAt(concurrentNoteId);
  await assert.rejects(photos.add(concurrentNoteId, ownerId, newPhoto, 'image/png'), {
    code: 'NOTE_PHOTO_LIMIT_REACHED'
  });
  assert.deepEqual(await updatedAt(concurrentNoteId), fullTimestamp);

  await photos.delete(concurrentNoteId, ownerId, list[3].id);
  const replacement = await photos.add(concurrentNoteId, ownerId, newPhoto, 'image/png');
  assert.equal(replacement.sort_order, 10);
  assert.equal(await photos.countByNote(concurrentNoteId, ownerId), 10);
});
