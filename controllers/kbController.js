const { KnowledgeBase } = require('../models');
const { upsertToMilvus, removeFromMilvus } = require('../services/milvus');
const multer = require('multer');
const path = require('path');
const fs = require('fs').promises;
const pdf = require('pdf-parse');
const mammoth = require('mammoth');
const PDFParser = require('pdf2json');

// Configure multer for file uploads
const storage = multer.diskStorage({
  destination: async (req, file, cb) => {
    const uploadDir = path.join(__dirname, '../uploads');
    try {
      await fs.mkdir(uploadDir, { recursive: true });
      cb(null, uploadDir);
    } catch (error) {
      cb(error);
    }
  },
  filename: (req, file, cb) => {
    const uniqueSuffix = Date.now() + '-' + Math.round(Math.random() * 1E9);
    cb(null, uniqueSuffix + '-' + file.originalname);
  }
});

const upload = multer({
  storage,
  limits: { fileSize: 10 * 1024 * 1024 }, // 10MB limit
  fileFilter: (req, file, cb) => {
    const allowedTypes = ['.pdf', '.doc', '.docx', '.txt', '.jpg', '.jpeg', '.png', '.gif', '.bmp', '.html', '.htm', '.md', '.json'];
    const ext = path.extname(file.originalname).toLowerCase();
    if (allowedTypes.includes(ext)) {
      cb(null, true);
    } else {
      cb(new Error('Invalid file type. Allowed: PDF, DOC, DOCX, TXT, Images (JPG, PNG, GIF, BMP), HTML, MD, JSON'));
    }
  }
});

// Extract text from PDF using pdf2json as fallback
async function extractTextWithPdf2Json(filePath) {
  return new Promise((resolve, reject) => {
    const pdfParser = new PDFParser();
    
    pdfParser.on('pdfParser_dataError', errData => {
      reject(new Error(errData.parserError));
    });
    
    pdfParser.on('pdfParser_dataReady', pdfData => {
      try {
        // Extract text from all pages
        let text = '';
        if (pdfData.Pages) {
          pdfData.Pages.forEach(page => {
            if (page.Texts) {
              page.Texts.forEach(textItem => {
                if (textItem.R) {
                  textItem.R.forEach(r => {
                    if (r.T) {
                      text += decodeURIComponent(r.T) + ' ';
                    }
                  });
                }
              });
              text += '\n';
            }
          });
        }
        resolve(text.trim());
      } catch (error) {
        reject(error);
      }
    });
    
    pdfParser.loadPDF(filePath);
  });
}

// Extract text from uploaded file
async function extractTextFromFile(filePath, mimeType) {
  const ext = path.extname(filePath).toLowerCase();
  
  try {
    if (ext === '.pdf') {
      const dataBuffer = await fs.readFile(filePath);
      
      // Try parsing with pdf-parse first
      try {
        const data = await pdf(dataBuffer, {
          max: 0, // Parse all pages
        });
        
        if (data.text && data.text.trim().length > 0) {
          console.log('Successfully extracted text using pdf-parse');
          return data.text;
        }
      } catch (pdfParseError) {
        console.log('pdf-parse failed, trying pdf2json fallback:', pdfParseError.message);
      }
      
      // Fallback to pdf2json
      try {
        const text = await extractTextWithPdf2Json(filePath);
        if (text && text.trim().length > 0) {
          console.log('Successfully extracted text using pdf2json');
          return text;
        }
      } catch (pdf2jsonError) {
        console.log('pdf2json also failed:', pdf2jsonError.message);
      }
      
      // If both methods fail
      throw new Error('Unable to extract text from PDF. The file may be corrupted, password-protected, or contain only images. Please try converting it to TXT format.');
      
    } else if (ext === '.docx') {
      const result = await mammoth.extractRawText({ path: filePath });
      return result.value;
    } else if (ext === '.txt' || ext === '.md') {
      return await fs.readFile(filePath, 'utf-8');
    } else if (ext === '.html' || ext === '.htm') {
      const htmlContent = await fs.readFile(filePath, 'utf-8');
      // Basic HTML tag stripping
      return htmlContent.replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ').trim();
    } else if (ext === '.json') {
      const jsonContent = await fs.readFile(filePath, 'utf-8');
      const parsed = JSON.parse(jsonContent);
      return JSON.stringify(parsed, null, 2);
    } else if (['.jpg', '.jpeg', '.png', '.gif', '.bmp'].includes(ext)) {
      // For images, return metadata info
      return `Image file: ${path.basename(filePath)} (${ext.substring(1).toUpperCase()} format)`;
    } else if (ext === '.doc') {
      // Basic text extraction for .doc files
      const buffer = await fs.readFile(filePath);
      return buffer.toString('utf-8').replace(/[^\x20-\x7E\n]/g, ' ');
    }
    throw new Error('Unsupported file type');
  } catch (error) {
    // Re-throw with original message if it's already formatted
    if (error.message.includes('corrupted') || error.message.includes('password-protected') || error.message.includes('Unable to extract')) {
      throw error;
    }
    throw new Error(`Failed to extract text: ${error.message}`);
  }
}

exports.getAll = async (req, res) => {
  try {
    const userId = req.user.id;
    const items = await KnowledgeBase.findAll({ where: { userId }, order: [['createdAt', 'DESC']] });
    res.json(items);
  } catch (error) {
    res.status(500).json({ message: error.message });
  }
};

exports.create = async (req, res) => {
  try {
    const { key, value } = req.body;
    const userId = req.user.id;
    const item = await KnowledgeBase.create({ key, value, userId });
    
    // Index in Milvus
    await upsertToMilvus(item.id, `${key}: ${value}`, { userId, key });
    
    res.status(201).json(item);
  } catch (error) {
    res.status(500).json({ message: error.message });
  }
};

exports.update = async (req, res) => {
  try {
    const { id } = req.params;
    const { key, value } = req.body;
    const userId = req.user.id;
    
    const item = await KnowledgeBase.findOne({ where: { id, userId } });
    if (!item) return res.status(404).json({ message: 'Item not found' });
    
    item.key = key;
    item.value = value;
    await item.save();
    
    // Re-index in Milvus
    await upsertToMilvus(item.id, `${key}: ${value}`, { userId, key });
    
    res.json(item);
  } catch (error) {
    res.status(500).json({ message: error.message });
  }
};

exports.delete = async (req, res) => {
  try {
    const { id } = req.params;
    const userId = req.user.id;
    
    const item = await KnowledgeBase.findOne({ where: { id, userId } });
    if (!item) return res.status(404).json({ message: 'Item not found' });
    
    await item.destroy();
    
    // Remove from Milvus
    await removeFromMilvus(id);
    
    res.json({ message: 'Item deleted' });
  } catch (error) {
    res.status(500).json({ message: error.message });
  }
};

// Upload document endpoint
exports.uploadDocument = async (req, res) => {
  try {
    if (!req.file) {
      return res.status(400).json({ message: 'No file uploaded' });
    }

    const userId = req.user.id;
    const filePath = req.file.path;
    const fileName = req.file.originalname;
    const fileSize = req.file.size;

    console.log(`Processing file upload: ${fileName} (${fileSize} bytes)`);

    // Extract text from the document
    let extractedText;
    try {
      extractedText = await extractTextFromFile(filePath, req.file.mimetype);
    } catch (extractError) {
      console.error('Text extraction error:', extractError.message);
      await fs.unlink(filePath); // Clean up the file
      return res.status(400).json({ 
        message: extractError.message.includes('corrupted') || extractError.message.includes('password-protected')
          ? extractError.message
          : `Unable to extract text from this file. ${extractError.message}`
      });
    }
    
    if (!extractedText || extractedText.trim().length === 0) {
      await fs.unlink(filePath); // Clean up the file
      return res.status(400).json({ 
        message: 'No text could be extracted from the document. The file may be empty, image-only, or in an unsupported format.' 
      });
    }

    console.log(`Successfully extracted ${extractedText.length} characters from ${fileName}`);

    // Create KB entry
    const item = await KnowledgeBase.create({
      key: fileName,
      value: extractedText,
      userId,
      type: 'document',
      fileName,
      fileSize
    });

    // Index in Milvus
    try {
      await upsertToMilvus(item.id, `${fileName}: ${extractedText}`, { userId, key: fileName });
      console.log(`Successfully indexed ${fileName} in Milvus`);
    } catch (milvusError) {
      console.error('Milvus indexing error:', milvusError.message);
      // Continue even if Milvus indexing fails - the data is still in the database
    }

    // Clean up the uploaded file after processing
    await fs.unlink(filePath);

    res.status(201).json(item);
  } catch (error) {
    console.error('Upload document error:', error);
    // Clean up file on error
    if (req.file && req.file.path) {
      try {
        await fs.unlink(req.file.path);
      } catch (unlinkError) {
        console.error('Error deleting file:', unlinkError);
      }
    }
    res.status(500).json({ 
      message: error.message || 'An error occurred while processing the document'
    });
  }
};

// Export multer upload middleware
exports.uploadMiddleware = upload.single('document');