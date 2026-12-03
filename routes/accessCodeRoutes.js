const express = require('express');
const { generateAccessCode, validateAccessCode } = require('../controllers/accessCodeController');
const { authMiddleware } = require('../middleware/authMiddleware');
const router = express.Router();

router.post('/', authMiddleware, generateAccessCode);
router.get('/:code', validateAccessCode);

module.exports = router;