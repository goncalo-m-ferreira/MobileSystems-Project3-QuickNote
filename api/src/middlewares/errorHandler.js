function errorHandler(err, req, res, next) {
  // Handle invalid JSON body syntax errors from express.json()
  if (err instanceof SyntaxError && err.status === 400 && 'body' in err) {
    return res.status(400).json({ error: 'Malformed JSON payload in request body.' });
  }

  // Handle multer file upload errors (e.g. file size limit exceeded)
  if (err && (err.name === 'MulterError' || err.code === 'LIMIT_FILE_SIZE')) {
    if (err.code === 'LIMIT_FILE_SIZE') {
      return res.status(413).json({ error: 'Photo exceeds the maximum allowed size of 5MB.' });
    }
    return res.status(400).json({ error: 'Invalid photo upload.' });
  }

  if (err.type === 'entity.too.large' && err.status === 413) {
    return res.status(413).json({ error: 'Request body is too large.' });
  }

  if (err instanceof URIError && err.status === 400) {
    return res.status(400).json({ error: 'Malformed URL parameter.' });
  }

  const statusCode = err.statusCode ?? err.status;
  if (Number.isInteger(statusCode) && statusCode >= 400 && statusCode < 500) {
    return res.status(statusCode).json({ error: 'Invalid request.' });
  }

  console.error('Unhandled request error.');
  return res.status(500).json({ error: 'Internal server error.' });
}

module.exports = errorHandler;
