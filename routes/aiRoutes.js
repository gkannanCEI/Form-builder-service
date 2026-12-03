const express = require('express');
const multer = require('multer');
const { startIngestion, clarify, generateOutline, generateForm, autoFill, chat, chatWithDocument, suggestField, fillerChat, fillerChatWithDocument } = require('../controllers/aiController');
const { authMiddleware } = require('../middleware/authMiddleware');
const router = express.Router();

const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: 10 * 1024 * 1024 }, // 10 MB
  fileFilter: (req, file, cb) => {
    const allowedDocuments = [
      'application/pdf', 
      'application/msword', 
      'application/vnd.openxmlformats-officedocument.wordprocessingml.document', 
      'text/markdown', 
      'text/plain',
      'text/html'
    ];
    
    const allowedImages = [
      'image/png',
      'image/jpeg',
      'image/jpg',
      'image/gif',
      'image/bmp',
      'image/webp'
    ];
    
    const allAllowed = [...allowedDocuments, ...allowedImages];
    
    if (allAllowed.includes(file.mimetype) || file.originalname.endsWith('.md') || file.originalname.endsWith('.html') || file.originalname.endsWith('.htm')) {
      cb(null, true);
    } else {
      cb(new Error('Only PDF, Word (.doc/.docx), Markdown (.md), HTML (.html/.htm), and image files (PNG, JPEG, GIF, BMP, WebP) are supported'));
    }
  }
});

router.use(authMiddleware);

router.post('/start', startIngestion);
router.post('/clarify', clarify);
router.post('/outline', generateOutline);
router.post('/generate', generateForm);
router.post('/fill', autoFill);
router.post('/chat', chat);
router.post('/chat-with-doc', upload.single('document'), chatWithDocument);
router.post('/suggest-field', suggestField);
router.post('/filler-chat', fillerChat);
router.post('/filler-chat-with-doc', upload.single('document'), fillerChatWithDocument);

module.exports = router;
