const express = require('express');
const router = express.Router();
const fileUploadController = require('../controllers/fileUploadController');
const { authMiddleware } = require('../middleware/authMiddleware');

router.use(authMiddleware);

router.post('/upload', fileUploadController.uploadMiddleware, fileUploadController.uploadFile);

module.exports = router;
