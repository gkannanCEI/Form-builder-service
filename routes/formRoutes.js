const express = require('express');
const { createForm, getForms, getFormById, updateForm, deleteForm, publishForm, assignFormToRound, assignRound, addSection, addField, verifyFormAccess } = require('../controllers/formController');
const { authMiddleware, optionalAuthMiddleware } = require('../middleware/authMiddleware');
const router = express.Router();

// Public/Optional routes
router.get('/:id', optionalAuthMiddleware, getFormById);
router.post('/:id/verify-access', verifyFormAccess);

// Protected routes
router.use(authMiddleware);

router.post('/', createForm);
router.get('/', getForms);
router.put('/:id', updateForm);
router.delete('/:id', deleteForm);
router.post('/:id/publish', publishForm);
router.post('/:id/assign-round', assignFormToRound);

router.post('/:formId/sections', addSection);
router.post('/sections/:sectionId/fields', addField);

module.exports = router;
