const multer = require('multer');
const path = require('path');
const fs = require('fs').promises;
const pdf = require('pdf-parse');
const mammoth = require('mammoth');
const PDFParser = require('pdf2json');

// Helper to sanitize values for safe filenames
function sanitizeForFilename(str) {
  if (!str) return '';
  return str.toString()
    .replace(/[^a-zA-Z0-9_\-]/g, '_')
    .substring(0, 50);
}

// Configure multer for form file uploads
const storage = multer.diskStorage({
  destination: async (req, file, cb) => {
    const uploadDir = path.join(__dirname, '../uploads/submissions');
    try {
      await fs.mkdir(uploadDir, { recursive: true });
      cb(null, uploadDir);
    } catch (error) {
      cb(error);
    }
  },
  filename: (req, file, cb) => {
    const fieldId = req.query.fieldId ? sanitizeForFilename(req.query.fieldId) : 'file';
    const userId = req.query.userId ? sanitizeForFilename(req.query.userId) : 'anonymous';
    const uniqueSuffix = Date.now() + '-' + Math.round(Math.random() * 1E4);
    const cleanOrigName = file.originalname.replace(/[^a-zA-Z0-9_\.\-]/g, '_');
    cb(null, `${fieldId}_${userId}_${uniqueSuffix}_${cleanOrigName}`);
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
async function extractTextFromFile(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  
  try {
    if (ext === '.pdf') {
      const dataBuffer = await fs.readFile(filePath);
      
      try {
        const data = await pdf(dataBuffer, { max: 0 });
        if (data.text && data.text.trim().length > 0) {
          return data.text;
        }
      } catch (pdfParseError) {
        console.log('pdf-parse failed, trying pdf2json fallback');
      }
      
      try {
        const text = await extractTextWithPdf2Json(filePath);
        if (text && text.trim().length > 0) {
          return text;
        }
      } catch (pdf2jsonError) {
        console.log('pdf2json also failed');
      }
      
      throw new Error('Unable to extract text from PDF');
      
    } else if (ext === '.docx' || ext === '.doc') {
      try {
        const result = await mammoth.convertToHtml({ path: filePath });
        return JSON.stringify({ type: 'docx', html: result.value });
      } catch (err) {
        const result = await mammoth.extractRawText({ path: filePath });
        return JSON.stringify({ type: 'docx', html: `<p>${result.value.replace(/\n/g, '</p><p>')}</p>` });
      }
    } else if (ext === '.txt' || ext === '.md') {
      return await fs.readFile(filePath, 'utf-8');
    } else if (ext === '.html' || ext === '.htm') {
      const htmlContent = await fs.readFile(filePath, 'utf-8');
      return htmlContent.replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ').trim();
    } else if (ext === '.json') {
      const jsonContent = await fs.readFile(filePath, 'utf-8');
      const parsed = JSON.parse(jsonContent);
      return JSON.stringify(parsed, null, 2);
    } else if (ext === '.xlsx' || ext === '.csv') {
      const ExcelJS = require('exceljs');
      const workbook = new ExcelJS.Workbook();
      if (ext === '.xlsx') {
        await workbook.xlsx.readFile(filePath);
      } else {
        await workbook.csv.readFile(filePath);
      }
      
      const sheetsData = [];
      workbook.eachSheet((worksheet, sheetId) => {
        const rows = [];
        let rowCount = 0;
        worksheet.eachRow({ includeEmpty: true }, (row, rowNumber) => {
          if (rowCount < 35) {
            const values = Array.isArray(row.values) ? row.values.slice(1) : [];
            const cellStrings = values.map(v => {
              if (v && typeof v === 'object') {
                if (v.richText) {
                  return v.richText.map(rt => rt.text || '').join('');
                }
                if (v.text) return v.text;
                if (v.result !== undefined) return String(v.result);
                return JSON.stringify(v);
              }
              return v === null || v === undefined ? '' : String(v);
            });
            rows.push(cellStrings);
            rowCount++;
          }
        });
        sheetsData.push({
          name: worksheet.name || `Sheet ${sheetId}`,
          rows: rows
        });
      });

      return JSON.stringify({
        type: 'spreadsheet',
        sheets: sheetsData
      });
    } else if (['.jpg', '.jpeg', '.png', '.gif', '.bmp'].includes(ext)) {
      return `Image file: ${path.basename(filePath)}`;
    } else if (ext === '.doc') {
      const buffer = await fs.readFile(filePath);
      return buffer.toString('utf-8').replace(/[^\x20-\x7E\n]/g, ' ');
    }
    throw new Error('Unsupported file type');
  } catch (error) {
    throw new Error(`Failed to extract text: ${error.message}`);
  }
}

// Handle file upload for form submission
exports.uploadFile = async (req, res) => {
  try {
    if (!req.file) {
      return res.status(400).json({ message: 'No file uploaded' });
    }

    const rawPath = req.file.path.replace(/\\/g, '/');
    const uIndex = rawPath.indexOf('uploads/');
    const filePath = uIndex !== -1 ? rawPath.substring(uIndex) : rawPath;
    const fileName = req.file.originalname;
    const fileSize = req.file.size;
    const ext = path.extname(fileName).toLowerCase();

    let extractedText = null;
    
    // Try to extract text for supported formats
    if (['.pdf', '.docx', '.doc', '.txt', '.md', '.html', '.htm', '.json'].includes(ext)) {
      try {
        extractedText = await extractTextFromFile(filePath);
      } catch (extractError) {
        console.error('Text extraction error:', extractError.message);
      }
    }

    res.json({
      success: true,
      file: {
        path: filePath,
        name: fileName,
        size: fileSize,
        type: ext,
        extractedText
      }
    });
  } catch (error) {
    console.error('Upload file error:', error);
    if (req.file && req.file.path) {
      try {
        await fs.unlink(req.file.path);
      } catch (unlinkError) {
        console.error('Error deleting file:', unlinkError);
      }
    }
    res.status(500).json({ 
      message: error.message || 'An error occurred while processing the file'
    });
  }
};

// Export multer upload middleware
exports.uploadMiddleware = upload.single('file');
