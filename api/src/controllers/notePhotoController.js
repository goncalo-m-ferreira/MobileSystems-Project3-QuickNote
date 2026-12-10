const NotePhotoModel = require('../models/notePhotoModel');
const { MAX_PHOTO_BYTES, detectPhotoMimeType } = require('../utils/photoFile');

function isValidId(value, max) {
  return value.length <= max.length && /^[1-9][0-9]*$/.test(value) &&
    (value.length < max.length || value <= max);
}

function noteNotFound(res) {
  return res.status(404).json({ error: 'Note not found.' });
}

function photoNotFound(res) {
  return res.status(404).json({ error: 'Photo not found.' });
}

function photoError(res, error) {
  if (error.code === 'NOTE_PHOTO_LIMIT_REACHED' || error.code === 'NOTE_HAS_MULTIPLE_PHOTOS') {
    return res.status(409).json({ error: error.message });
  }
  console.error('Error handling note photo:', error);
  return res.status(500).json({ error: 'Internal server error handling note photo.' });
}

function sendPhoto(res, attachment) {
  const mimeType = detectPhotoMimeType(attachment.photo) || 'application/octet-stream';
  res.set('X-Content-Type-Options', 'nosniff');
  res.set('Cache-Control', 'private, no-store');
  return res.type(mimeType).send(attachment.photo);
}

async function savePhoto(req, res, isLegacy) {
  try {
    if (!req.file || req.file.buffer.length === 0) {
      return res.status(400).json({ error: 'A non-empty photo file is required.' });
    }
    if (req.file.buffer.length > MAX_PHOTO_BYTES) {
      return res.status(413).json({ error: 'Photo exceeds the maximum allowed size of 5MB.' });
    }
    const mimeType = detectPhotoMimeType(req.file.buffer);
    if (!mimeType || mimeType !== req.file.mimetype) {
      return res.status(400).json({ error: 'Upload a valid JPEG, PNG or WebP photo with the matching MIME type.' });
    }

    const { id } = req.params;
    const { userId } = req.user;
    if (isLegacy) {
      const saved = await NotePhotoModel.replaceSingle(id, userId, req.file.buffer, mimeType);
      if (!saved) return noteNotFound(res);
      return res.status(200).json({ message: 'Photo uploaded successfully.' });
    }

    const photo = await NotePhotoModel.add(id, userId, req.file.buffer, mimeType);
    if (!photo) return noteNotFound(res);
    return res.status(201)
      .location(`${req.baseUrl}/${id}/photos/${photo.id}`)
      .json({ message: 'Photo uploaded successfully.', photo });
  } catch (error) {
    return photoError(res, error);
  }
}

const NotePhotoController = {
  validateIds(req, res, next) {
    const { id, photoId } = req.params;
    if (!isValidId(id, '2147483647')) {
      return res.status(400).json({ error: 'Invalid note ID format or range.' });
    }
    if (photoId !== undefined && !isValidId(photoId, '9223372036854775807')) {
      return res.status(400).json({ error: 'Invalid photo ID format or range.' });
    }
    return next();
  },

  async requireOwnedNote(req, res, next) {
    try {
      if (await NotePhotoModel.countByNote(req.params.id, req.user.userId) === null) {
        return noteNotFound(res);
      }
      return next();
    } catch (error) {
      return photoError(res, error);
    }
  },

  async list(req, res) {
    try {
      const { id } = req.params;
      const { userId } = req.user;
      const photos = await NotePhotoModel.listByNote(id, userId);
      if (!photos.length && await NotePhotoModel.countByNote(id, userId) === null) {
        return noteNotFound(res);
      }
      return res.status(200).json({ photos });
    } catch (error) {
      return photoError(res, error);
    }
  },

  upload(req, res) {
    return savePhoto(req, res, false);
  },

  async get(req, res) {
    try {
      const { id, photoId } = req.params;
      const photo = await NotePhotoModel.findById(id, req.user.userId, photoId);
      if (!photo) return photoNotFound(res);
      return sendPhoto(res, photo);
    } catch (error) {
      return photoError(res, error);
    }
  },

  async delete(req, res) {
    try {
      const { id, photoId } = req.params;
      const deleted = await NotePhotoModel.delete(id, req.user.userId, photoId);
      if (!deleted) return photoNotFound(res);
      return res.status(200).json({ message: 'Photo deleted successfully.' });
    } catch (error) {
      return photoError(res, error);
    }
  },

  uploadLegacy(req, res) {
    return savePhoto(req, res, true);
  },

  async getLegacy(req, res) {
    try {
      const { id } = req.params;
      const { userId } = req.user;
      const photo = await NotePhotoModel.findFirstByNote(id, userId);
      if (photo) return sendPhoto(res, photo);
      if (await NotePhotoModel.countByNote(id, userId) === null) return noteNotFound(res);
      return res.status(404).json({ error: 'No photo found for this note.' });
    } catch (error) {
      return photoError(res, error);
    }
  },

  async deleteLegacy(req, res) {
    try {
      const deleted = await NotePhotoModel.deleteSingle(req.params.id, req.user.userId);
      if (!deleted) return noteNotFound(res);
      return res.status(200).json({ message: 'Photo deleted successfully.' });
    } catch (error) {
      return photoError(res, error);
    }
  }
};

module.exports = NotePhotoController;
