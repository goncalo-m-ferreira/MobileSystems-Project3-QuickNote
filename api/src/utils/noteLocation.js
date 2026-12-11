// Keep this Unicode whitespace set in sync with migration 002.
const BLANK_ADDRESS = /^[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]*$/u;
const INVALID_ADDRESS_CHARACTER = /[\u0000\uD800-\uDFFF]/u;

class NoteLocationValidationError extends Error {
  constructor(message) {
    super(message);
    this.name = 'NoteLocationValidationError';
    this.code = 'INVALID_NOTE_LOCATION';
  }
}

function validateNoteLocation(value) {
  if (value === undefined || value === null) return value;

  if (typeof value !== 'object' ||
      (Object.getPrototypeOf(value) !== Object.prototype && Object.getPrototypeOf(value) !== null)) {
    throw new NoteLocationValidationError('Location must be an object or null.');
  }

  const { latitude, longitude, address = null } = value;
  if (!Object.hasOwn(value, 'latitude') || !Number.isFinite(latitude) || latitude < -90 || latitude > 90) {
    throw new NoteLocationValidationError('Latitude must be a finite number between -90 and 90.');
  }
  if (!Object.hasOwn(value, 'longitude') || !Number.isFinite(longitude) || longitude < -180 || longitude > 180) {
    throw new NoteLocationValidationError('Longitude must be a finite number between -180 and 180.');
  }
  if (address !== null && (typeof address !== 'string' || address.length > 1000 ||
      INVALID_ADDRESS_CHARACTER.test(address) || BLANK_ADDRESS.test(address) || [...address].length > 500)) {
    throw new NoteLocationValidationError('Address must be non-blank Unicode text of at most 500 characters without NUL characters.');
  }

  return { latitude, longitude, address };
}

module.exports = { validateNoteLocation, NoteLocationValidationError };
