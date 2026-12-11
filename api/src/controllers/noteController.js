const NoteModel = require('../models/noteModel');
const { NoteLocationValidationError } = require('../utils/noteLocation');

const MAX_NOTE_ID = '2147483647';

function isValidNoteId(value) {
  return typeof value === 'string' && value.length > 0 && value.length <= MAX_NOTE_ID.length
    && value[0] !== '0' && !/[^0-9]/.test(value)
    && (value.length < MAX_NOTE_ID.length || value <= MAX_NOTE_ID);
}

const NoteController = {
  async getAll(req, res) {
    try {
      const notes = await NoteModel.findAllByUser(req.user.userId);
      return res.status(200).json({ notes });
    } catch {
      console.error('Error fetching notes.');
      return res.status(500).json({ error: 'Internal server error fetching notes.' });
    }
  },

  async getById(req, res) {
    try {
      if (!isValidNoteId(req.params.id)) {
        return res.status(400).json({ error: 'Invalid note ID format or range.' });
      }
      const noteId = parseInt(req.params.id, 10);

      const note = await NoteModel.findById(noteId);
      if (!note) {
        return res.status(404).json({ error: 'Note not found.' });
      }

      // Authorization check: Verify resource owner
      if (note.user_id !== req.user.userId) {
        return res.status(403).json({ error: 'Forbidden: You do not have permission to access this note.' });
      }

      return res.status(200).json({ note });
    } catch {
      console.error('Error fetching note.');
      return res.status(500).json({ error: 'Internal server error fetching note.' });
    }
  },

  async create(req, res) {
    try {
      const { title, content, location } = req.body ?? {};

      if (!title || typeof title !== 'string' || title.trim() === '') {
        return res.status(400).json({ error: 'Note title is required.' });
      }

      if (title.trim().length > 255) {
        return res.status(400).json({ error: 'Note title must not exceed 255 characters.' });
      }

      if (!content || typeof content !== 'string' || content.trim() === '') {
        return res.status(400).json({ error: 'Note content is required.' });
      }

      const newNote = await NoteModel.create(
        req.user.userId,
        title.trim(),
        content.trim(),
        location
      );

      return res.status(201).json({
        message: 'Note created successfully.',
        note: newNote
      });
    } catch (error) {
      if (error instanceof NoteLocationValidationError) {
        return res.status(400).json({ error: error.message });
      }
      console.error('Error creating note.');
      return res.status(500).json({ error: 'Internal server error creating note.' });
    }
  },

  async update(req, res) {
    try {
      if (!isValidNoteId(req.params.id)) {
        return res.status(400).json({ error: 'Invalid note ID format or range.' });
      }
      const noteId = parseInt(req.params.id, 10);

      const note = await NoteModel.findById(noteId);
      if (!note) {
        return res.status(404).json({ error: 'Note not found.' });
      }

      // Authorization check: Verify resource owner
      if (note.user_id !== req.user.userId) {
        return res.status(403).json({ error: 'Forbidden: You do not have permission to modify this note.' });
      }

      const { title, content, location } = req.body ?? {};

      if (!title || typeof title !== 'string' || title.trim() === '') {
        return res.status(400).json({ error: 'Note title is required.' });
      }

      if (title.trim().length > 255) {
        return res.status(400).json({ error: 'Note title must not exceed 255 characters.' });
      }

      if (!content || typeof content !== 'string' || content.trim() === '') {
        return res.status(400).json({ error: 'Note content is required.' });
      }

      const updatedNote = await NoteModel.update(
        noteId,
        req.user.userId,
        title.trim(),
        content.trim(),
        location
      );

      if (!updatedNote) return res.status(404).json({ error: 'Note not found.' });

      return res.status(200).json({
        message: 'Note updated successfully.',
        note: updatedNote
      });
    } catch (error) {
      if (error instanceof NoteLocationValidationError) {
        return res.status(400).json({ error: error.message });
      }
      console.error('Error updating note.');
      return res.status(500).json({ error: 'Internal server error updating note.' });
    }
  },

  async delete(req, res) {
    try {
      if (!isValidNoteId(req.params.id)) {
        return res.status(400).json({ error: 'Invalid note ID format or range.' });
      }
      const noteId = parseInt(req.params.id, 10);

      const note = await NoteModel.findById(noteId);
      if (!note) {
        return res.status(404).json({ error: 'Note not found.' });
      }

      // Authorization check: Verify resource owner
      if (note.user_id !== req.user.userId) {
        return res.status(403).json({ error: 'Forbidden: You do not have permission to delete this note.' });
      }

      const deleted = await NoteModel.delete(noteId, req.user.userId);
      if (!deleted) return res.status(404).json({ error: 'Note not found.' });
      return res.status(200).json({ message: 'Note deleted successfully.' });
    } catch {
      console.error('Error deleting note.');
      return res.status(500).json({ error: 'Internal server error deleting note.' });
    }
  }
};

module.exports = NoteController;
