const db = require('../db');

const MAX_PHOTOS_PER_NOTE = 10;

function validatePhotoId(photoId) {
  if (typeof photoId === 'number' && !Number.isSafeInteger(photoId)) {
    throw new TypeError('Pass BIGINT photo IDs as strings or bigints.');
  }
}

// All attachment mutations lock the parent before reading or writing its photos.
async function lockOwnedNote(client, noteId, userId) {
  const result = await client.query(
    'SELECT id FROM notes WHERE id = $1 AND user_id = $2 FOR UPDATE',
    [noteId, userId]
  );
  return result.rowCount === 1;
}

async function touchNote(client, noteId) {
  await client.query('UPDATE notes SET updated_at = clock_timestamp() WHERE id = $1', [noteId]);
}

async function insertPhoto(client, noteId, photo, mimeType, sortOrder) {
  const result = await client.query(
    `INSERT INTO note_photos (note_id, photo, mime_type, sort_order)
     VALUES ($1, $2, $3, $4)
     RETURNING id::text, note_id, mime_type, sort_order, created_at`,
    [noteId, photo, mimeType, sortOrder]
  );
  return result.rows[0];
}

// Call only after locking the parent note.
async function findSingleAttachment(client, noteId) {
  const { rows } = await client.query(
    'SELECT id::text FROM note_photos WHERE note_id = $1 ORDER BY sort_order LIMIT 2',
    [noteId]
  );
  if (rows.length > 1) {
    const error = new Error('This note has multiple photos. Use the individual photo endpoint.');
    error.code = 'NOTE_HAS_MULTIPLE_PHOTOS';
    throw error;
  }
  return rows[0] || null;
}

const NotePhotoModel = {
  async listByNote(noteId, userId) {
    const result = await db.query(
      `SELECT p.id::text, p.note_id, p.mime_type, p.sort_order, p.created_at
       FROM note_photos p
       JOIN notes n ON n.id = p.note_id
       WHERE n.id = $1 AND n.user_id = $2
       ORDER BY p.sort_order`,
      [noteId, userId]
    );
    return result.rows;
  },

  async findById(noteId, userId, photoId) {
    validatePhotoId(photoId);
    const result = await db.query(
      `SELECT p.id::text, p.note_id, p.mime_type, p.sort_order, p.created_at, p.photo
       FROM note_photos p
       JOIN notes n ON n.id = p.note_id
       WHERE n.id = $1 AND n.user_id = $2 AND p.id = $3`,
      [noteId, userId, photoId]
    );
    return result.rows[0] || null;
  },

  async add(noteId, userId, photo, mimeType) {
    return db.withTransaction(async (client) => {
      if (!(await lockOwnedNote(client, noteId, userId))) return null;

      const { rows: [positions] } = await client.query(
        `SELECT COUNT(*)::integer AS count, COALESCE(MAX(sort_order), -1) + 1 AS next_position
         FROM note_photos
         WHERE note_id = $1`,
        [noteId]
      );
      if (positions.count >= MAX_PHOTOS_PER_NOTE) {
        const error = new Error(`A note can have at most ${MAX_PHOTOS_PER_NOTE} photos.`);
        error.code = 'NOTE_PHOTO_LIMIT_REACHED';
        throw error;
      }

      const added = await insertPhoto(client, noteId, photo, mimeType, positions.next_position);
      await touchNote(client, noteId);
      return added;
    });
  },

  async delete(noteId, userId, photoId) {
    validatePhotoId(photoId);
    return db.withTransaction(async (client) => {
      if (!(await lockOwnedNote(client, noteId, userId))) return null;

      const result = await client.query(
        `DELETE FROM note_photos
         WHERE note_id = $1 AND id = $2
         RETURNING id::text`,
        [noteId, photoId]
      );
      if (result.rowCount === 0) return null;

      await touchNote(client, noteId);
      return result.rows[0];
    });
  },

  async findFirstByNote(noteId, userId) {
    const result = await db.query(
      `SELECT p.photo, p.mime_type
       FROM note_photos p
       JOIN notes n ON n.id = p.note_id
       WHERE n.id = $1 AND n.user_id = $2
       ORDER BY p.sort_order
       LIMIT 1`,
      [noteId, userId]
    );
    return result.rows[0] || null;
  },

  async replaceSingle(noteId, userId, photo, mimeType) {
    return db.withTransaction(async (client) => {
      if (!(await lockOwnedNote(client, noteId, userId))) return false;

      const existing = await findSingleAttachment(client, noteId);
      if (existing) {
        await client.query(
          'UPDATE note_photos SET photo = $1, mime_type = $2 WHERE note_id = $3 AND id = $4',
          [photo, mimeType, noteId, existing.id]
        );
      } else {
        await insertPhoto(client, noteId, photo, mimeType, 0);
      }

      await touchNote(client, noteId);
      return true;
    });
  },

  async deleteSingle(noteId, userId) {
    return db.withTransaction(async (client) => {
      if (!(await lockOwnedNote(client, noteId, userId))) return false;

      const existing = await findSingleAttachment(client, noteId);
      if (existing) {
        await client.query('DELETE FROM note_photos WHERE note_id = $1 AND id = $2', [noteId, existing.id]);
        await touchNote(client, noteId);
      }
      return true;
    });
  },

  async countByNote(noteId, userId) {
    const result = await db.query(
      `SELECT COUNT(p.id)::integer AS count
       FROM notes n
       LEFT JOIN note_photos p ON p.note_id = n.id
       WHERE n.id = $1 AND n.user_id = $2
       GROUP BY n.id`,
      [noteId, userId]
    );
    return result.rows[0]?.count ?? null;
  }
};

module.exports = NotePhotoModel;
