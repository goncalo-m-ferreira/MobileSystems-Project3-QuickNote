const assert = require('node:assert/strict');
const { test } = require('node:test');
const { validateNoteLocation, NoteLocationValidationError } = require('../src/utils/noteLocation');

const coordinates = { latitude: 52.2297, longitude: -21.0122 };

function rejects(value) {
  assert.throws(() => validateNoteLocation(value), (error) =>
    error instanceof NoteLocationValidationError && error.code === 'INVALID_NOTE_LOCATION'
  );
}

test('distinguishes omitted and null locations', () => {
  assert.equal(validateNoteLocation(), undefined);
  assert.equal(validateNoteLocation(null), null);
});

test('accepts finite coordinates, zero and exact boundaries', () => {
  for (const pair of [coordinates, { latitude: 0, longitude: 0 },
    { latitude: -90, longitude: -180 }, { latitude: 90, longitude: 180 }]) {
    assert.deepEqual(validateNoteLocation(pair), { ...pair, address: null });
    assert.deepEqual(validateNoteLocation({ ...pair, address: null }), { ...pair, address: null });
  }
});

test('rejects invalid object shapes and partial coordinate pairs', () => {
  for (const value of [false, 0, 'location', [], new Date(), {}, { address: 'Example' },
    { latitude: 0 }, { longitude: 0 }, { latitude: null, longitude: 0 },
    { latitude: 0, longitude: undefined }, Object.create(coordinates)]) {
    rejects(value);
  }
});

test('rejects coordinates with the wrong type or outside the finite bounds', () => {
  for (const number of ['0', false, true, [], NaN, Infinity, -Infinity, 90.01, -90.01]) {
    rejects({ ...coordinates, latitude: number });
  }
  for (const number of ['0', false, NaN, Infinity, -Infinity, 180.01, -180.01]) {
    rejects({ ...coordinates, longitude: number });
  }
});

test('preserves international addresses and counts Unicode code points', () => {
  for (const address of ['  Praça do Comércio, Lisboa  ', '東京都', 'é'.repeat(500),
    '𠮷'.repeat(500), 'a'.repeat(499) + '𠮷']) {
    assert.deepEqual(validateNoteLocation({ ...coordinates, address }), { ...coordinates, address });
  }
  rejects({ ...coordinates, address: 'é'.repeat(501) });
  rejects({ ...coordinates, address: '𠮷'.repeat(501) });
  rejects({ ...coordinates, address: 'a'.repeat(500) + '𠮷' });
});

test('rejects migration whitespace, NUL and malformed Unicode in addresses', () => {
  const whitespace = '\u0009\u000A\u000B\u000C\u000D\u0020\u0085\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000';
  for (const character of whitespace) rejects({ ...coordinates, address: character });

  for (const address of ['', whitespace, 'a\0b', '\uD800', '\uDC00', '\uD800x\uDC00', 42, true, []]) {
    rejects({ ...coordinates, address });
  }

  // JavaScript trim also removes the BOM, which migration 002 does not treat as whitespace.
  assert.equal(validateNoteLocation({ ...coordinates, address: '\uFEFF' }).address, '\uFEFF');
});

test('validation errors omit submitted address and coordinate values', () => {
  assert.throws(() => validateNoteLocation({
    latitude: 444.555, longitude: 222.333, address: 'Private address'
  }), (error) => !/444\.555|222\.333|Private address/.test(error.message));
});
