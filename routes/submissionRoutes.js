const express = require('express');
const { submitForm, getSubmissions, exportSubmissions } = require('../controllers/submissionController');
const { authMiddleware, optionalAuthMiddleware } = require('../middleware/authMiddleware');
const router = express.Router();

router.post('/', optionalAuthMiddleware, submitForm);
router.get('/:formId', authMiddleware, getSubmissions);
router.get('/export/:formId', authMiddleware, exportSubmissions);

module.exports = router;