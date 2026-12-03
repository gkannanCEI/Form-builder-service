const express = require('express');
const router = express.Router();
const kbController = require('../controllers/kbController');
const { authMiddleware } = require('../middleware/authMiddleware');

router.use(authMiddleware);

router.get('/', kbController.getAll);
router.post('/', kbController.create);
router.post('/upload', kbController.uploadMiddleware, kbController.uploadDocument);
router.put('/:id', kbController.update);
router.delete('/:id', kbController.delete);

module.exports = router;