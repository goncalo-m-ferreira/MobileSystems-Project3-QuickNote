const express = require('express');
const multer = require('multer');
const NoteController = require('../controllers/noteController');
const NotePhotoController = require('../controllers/notePhotoController');
const authenticateToken = require('../middlewares/authMiddleware');
const { MAX_PHOTO_BYTES } = require('../utils/photoFile');

const upload = multer({
  storage: multer.memoryStorage(),
  // Leave room for an exact-limit file. The controller checks the final byte count.
  limits: { fileSize: MAX_PHOTO_BYTES + 1, files: 1, fields: 0 }
}).single('photo');

function parsePhotoUpload(req, res, next) {
  upload(req, res, (error) => {
    if (!error || error instanceof multer.MulterError) return next(error);
    return res.status(400).json({ error: 'Invalid multipart photo upload.' });
  });
}

const router = express.Router();

router.use(authenticateToken);

router.get('/', NoteController.getAll);
router.get('/:id', NoteController.getById);
router.post('/', NoteController.create);
router.put('/:id', NoteController.update);
router.delete('/:id', NoteController.delete);

const { validateIds, requireOwnedNote } = NotePhotoController;

router.get('/:id/photos', validateIds, NotePhotoController.list);
router.post('/:id/photos', validateIds, requireOwnedNote, parsePhotoUpload, NotePhotoController.upload);
router.get('/:id/photos/:photoId', validateIds, NotePhotoController.get);
router.delete('/:id/photos/:photoId', validateIds, NotePhotoController.delete);

router.get('/:id/photo', validateIds, NotePhotoController.getLegacy);
router.put('/:id/photo', validateIds, requireOwnedNote, parsePhotoUpload, NotePhotoController.uploadLegacy);
router.delete('/:id/photo', validateIds, NotePhotoController.deleteLegacy);

module.exports = router;
