const express = require('express');

const app = express();
const PORT = process.env.PORT || 3000;

app.get('/health', (req, res) => {
  res.status(200).json({
    status: 'maintenance',
    service: 'QuickNote API'
  });
});

app.use((req, res) => {
  res.status(503).json({
    error: 'QuickNote is temporarily under maintenance.'
  });
});

app.listen(PORT, () => {
  console.log('QuickNote API running in maintenance mode');
});