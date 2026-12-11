const db = require('../db');
const { validateNoteLocation } = require('../utils/noteLocation');

const NOTE_COLUMNS = 'id, user_id, title, content, created_at, updated_at, latitude, longitude, location_address';

function mapNote(row) {
  if (!row) return null;
  const { latitude, longitude, location_address, ...note } = row;
  return { ...note, location: latitude === null ? null : { latitude, longitude, address: location_address } };
}

const NoteModel = {
  async findAllByUser(userId) {
    const result = await db.query(
      `SELECT ${NOTE_COLUMNS}
       FROM notes
       WHERE user_id = $1
       ORDER BY updated_at DESC`,
      [userId]
    );
    return result.rows.map(mapNote);
  },

  async findById(id) {
    const result = await db.query(
      `SELECT ${NOTE_COLUMNS}
       FROM notes
       WHERE id = $1`,
      [id]
    );
    return mapNote(result.rows[0]);
  },

  async create(userId, title, content = '', location) {
    const validated = validateNoteLocation(location);
    const result = await db.query(
      `INSERT INTO notes (user_id, title, content, latitude, longitude, location_address)
       VALUES ($1, $2, $3, $4, $5, $6)
       RETURNING ${NOTE_COLUMNS}`,
      [userId, title.trim(), content, validated?.latitude ?? null, validated?.longitude ?? null, validated?.address ?? null]
    );
    return mapNote(result.rows[0]);
  },

  async update(id, userId, title, content, location) {
    const validated = validateNoteLocation(location);
    const params = [title.trim(), content, id, userId];
    let locationSet = '';
    if (validated !== undefined) {
      locationSet = ', latitude = $5, longitude = $6, location_address = $7';
      params.push(validated?.latitude ?? null, validated?.longitude ?? null, validated?.address ?? null);
    }
    const result = await db.query(
      `UPDATE notes
       SET title = $1, content = $2, updated_at = CURRENT_TIMESTAMP${locationSet}
       WHERE id = $3 AND user_id = $4
       RETURNING ${NOTE_COLUMNS}`,
      params
    );
    return mapNote(result.rows[0]);
  },

  async delete(id, userId) {
    const result = await db.query(
      `DELETE FROM notes
       WHERE id = $1 AND user_id = $2
       RETURNING id`,
      [id, userId]
    );
    return result.rows[0] || null;
  }
};

module.exports = NoteModel;
