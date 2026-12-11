const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { before, test } = require('node:test');

const port = process.env.QUICKNOTE_TEST_PG_PORT;
if (!port || !/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
  throw new Error('Set QUICKNOTE_TEST_PG_PORT to the disposable PostgreSQL port.');
}

process.env.DATABASE_URL = 'postgresql://postgres:quicknote_test@127.0.0.1:' + port + '/quicknote_location_model_test';
const db = require('../src/db');
const notes = require('../src/models/noteModel');
const photos = require('../src/models/notePhotoModel');

const ownerId = 1;
const otherId = 2;
const warsaw = { latitude: 52.2297, longitude: 21.0122, address: 'Warsaw, Poland' };
const coordinatesOnly = { latitude: 0, longitude: -180 };
const originalPhoto = Buffer.from([0, 255, 128, 92]);
const newPhoto = Buffer.from([127, 0, 253]);
let legacyId;

before(async () => {
  const { rows: [schema] } = await db.query("SELECT to_regclass('users') AS users");
  assert.equal(schema.users, null, 'Tests require an unused disposable database.');
  await db.initDb();
  await db.query(
    'INSERT INTO users (id, email, password_hash) VALUES ($1, $2, $3), ($4, $5, $3)',
    [ownerId, 'owner@example.invalid', 'synthetic-hash', otherId, 'other@example.invalid']
  );
  const { rows: [note] } = await db.query(
    "INSERT INTO notes (user_id, title, photo, photo_mime_type) VALUES ($1, 'Legacy', $2, 'image/png') RETURNING id",
    [ownerId, originalPhoto]
  );
  legacyId = note.id;
  for (const file of ['001_note_photos.sql', '002_note_location.sql']) {
    await db.query(readFileSync(join(__dirname, '../migrations', file), 'utf8'));
  }
});

test('creates and reads absent, addressed and coordinate-only locations', async () => {
  const absent = await notes.create(ownerId, ' No location ');
  assert.deepEqual(absent, {
    id: absent.id, user_id: ownerId, title: 'No location', content: '',
    created_at: absent.created_at, updated_at: absent.updated_at, location: null
  });
  assert.ok(absent.created_at instanceof Date && absent.updated_at instanceof Date);
  assert.deepEqual(await notes.findById(absent.id), absent);
  assert.equal((await notes.create(ownerId, 'Explicit null', 'text', null)).location, null);
  const address = '𠮷'.repeat(500);
  const addressed = await notes.create(ownerId, 'Address', 'text', { ...warsaw, address });
  assert.deepEqual((await notes.findById(addressed.id)).location, { ...warsaw, address });
  const coordinates = await notes.create(ownerId, 'Coordinates', 'text', coordinatesOnly);
  assert.deepEqual(coordinates.location, { ...coordinatesOnly, address: null });
});

test('reads migrated notes and lists the different location states by owner', async () => {
  const legacy = await notes.findById(legacyId);
  assert.equal(legacy.location, null);
  assert.equal(await notes.findById(99999), null);
  const addressed = await notes.create(ownerId, 'Addressed', 'text', warsaw);
  const bare = await notes.create(ownerId, 'Bare', 'text', coordinatesOnly);
  const other = await notes.create(otherId, 'Other note', 'text', warsaw);
  const list = await notes.findAllByUser(ownerId);
  assert.deepEqual(list.find(({ id }) => id === legacyId), legacy);
  assert.deepEqual(list.find(({ id }) => id === addressed.id), addressed);
  assert.deepEqual(list.find(({ id }) => id === bare.id), bare);
  assert.ok(list.every(({ user_id }) => user_id === ownerId));
  assert.deepEqual(await notes.findAllByUser(otherId), [other]);
});

test('preserves, replaces and removes locations while writing note text', async () => {
  const note = await notes.create(ownerId, 'Original', 'original content', warsaw);
  const kept = await notes.update(note.id, ownerId, ' Edited ', 'new content');
  assert.deepEqual(kept, { ...note, updated_at: kept.updated_at, title: 'Edited', content: 'new content' });
  assert.ok(kept.updated_at >= note.updated_at);
  const replacement = { latitude: -23.55, longitude: -46.63, address: 'São Paulo' };
  const replaced = await notes.update(note.id, ownerId, 'Replace', 'replacement content', replacement);
  assert.deepEqual(replaced.location, replacement);
  assert.equal(replaced.content, 'replacement content');
  const noAddress = await notes.update(note.id, ownerId, 'Coordinates only', 'coordinates', coordinatesOnly);
  assert.deepEqual(noAddress.location, { ...coordinatesOnly, address: null });
  const removed = await notes.update(note.id, ownerId, 'Remove', 'last content', null);
  assert.deepEqual(await notes.findById(note.id), removed);
  assert.equal(removed.location, null);
  assert.equal(removed.content, 'last content');
});

test('invalid inputs and cross-owner mutations leave records untouched', async () => {
  const note = await notes.create(ownerId, 'Protected', 'original', warsaw);
  await assert.rejects(notes.update(note.id, ownerId, 'Bad', 'discard', { latitude: 0 }),
    { code: 'INVALID_NOTE_LOCATION' });
  await assert.rejects(notes.create(ownerId, 'Bad', 'discard', { ...warsaw, address: 'a\0b' }),
    { code: 'INVALID_NOTE_LOCATION' });
  assert.equal(await notes.update(note.id, otherId, 'Wrong owner', 'discard', null), null);
  assert.equal(await notes.delete(note.id, otherId), null);
  assert.deepEqual(await notes.findById(note.id), note);
  assert.ok((await notes.findAllByUser(ownerId)).every(({ title }) => title !== 'Bad'));
});

test('location and photo mutations preserve each other and note deletion cascades', async () => {
  const [migrated] = await photos.listByNote(legacyId, ownerId);
  await notes.update(legacyId, ownerId, 'Located', 'text', warsaw);
  assert.deepEqual(await photos.listByNote(legacyId, ownerId), [migrated]);
  assert.deepEqual((await photos.findById(legacyId, ownerId, migrated.id)).photo, originalPhoto);

  const added = await photos.add(legacyId, ownerId, newPhoto, 'image/jpeg');
  assert.deepEqual((await notes.findById(legacyId)).location, warsaw);
  await notes.update(legacyId, ownerId, 'Moved', 'text', coordinatesOnly);
  assert.deepEqual(await photos.listByNote(legacyId, ownerId), [migrated, added]);
  assert.deepEqual((await photos.findById(legacyId, ownerId, added.id)).photo, newPhoto);
  assert.deepEqual(await photos.delete(legacyId, ownerId, added.id), { id: added.id });
  assert.deepEqual((await notes.findById(legacyId)).location, { ...coordinatesOnly, address: null });

  assert.deepEqual(await notes.delete(legacyId, ownerId), { id: legacyId });
  assert.equal(await notes.findById(legacyId), null);
  const { rowCount } = await db.query('SELECT 1 FROM note_photos WHERE note_id = $1', [legacyId]);
  assert.equal(rowCount, 0);
});

test('concurrent text-only and location-changing updates retain the location', async () => {
  const note = await notes.create(ownerId, 'Concurrent', 'starting text');
  const [located, edited] = await Promise.all([
    notes.update(note.id, ownerId, 'Location write', 'location text', warsaw),
    notes.update(note.id, ownerId, 'Text write', 'text edit')
  ]);
  assert.deepEqual(located.location, warsaw);
  const finalNote = await notes.findById(note.id);
  assert.deepEqual(finalNote.location, warsaw);
  assert.ok([located, edited].some(({ title, content }) => finalNote.title === title && finalNote.content === content));
});
