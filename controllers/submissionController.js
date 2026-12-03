const { Submission, Form, Section, Field } = require('../models');
const { isOwner } = require('./formController');
const { evaluateProcessRules, validateAllFields } = require('../services/ruleEngine');
const ExcelJS = require('exceljs');
const path = require('path');
const fs = require('fs');
const AdmZip = require('adm-zip');

const submitForm = async (req, res) => {
  try {
    const { formId, data, overrides } = req.body;
    const form = await Form.findByPk(formId, {
      include: [
        {
          model: Section,
          include: [Field]
        }
      ]
    });
    if (!form) return res.status(404).json({ message: 'Form not found' });

    if (form.status !== 'published') {
      return res.status(400).json({ message: 'This form is not yet published and cannot accept submissions' });
    }

    // 1. Field-Level Validation (uses structure.sections as source of truth)
    const fieldErrors = validateAllFields(form, data);
    if (Object.keys(fieldErrors).length > 0) {
      return res.status(400).json({ message: 'Validation failed', fieldErrors });
    }

    // 2. Process Level Validation (Gatekeeper)
    const processErrors = evaluateProcessRules(form, data, overrides || []);
    if (processErrors.length > 0) {
      return res.status(400).json({ 
        message: 'Process validation failed', 
        processErrors 
      });
    }

    const submission = await Submission.create({
      formId,
      data,
      userId: req.user ? req.user.id : null
    });
    res.status(201).json(submission);
  } catch (error) {
    console.error('Submission error:', error);
    res.status(500).json({ error: error.message });
  }
};

const getSubmissions = async (req, res) => {
  try {
    const { formId } = req.params;
    
    // Verify form ownership
    const form = await Form.findByPk(formId);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    const submissions = await Submission.findAll({
      where: { formId },
      order: [['createdAt', 'DESC']]
    });
    res.json(submissions);
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

const exportSubmissions = async (req, res) => {
  try {
    const { formId } = req.params;
    
    // Verify form ownership and get structure
    const form = await Form.findByPk(formId, {
      include: [
        {
          model: Section,
          include: [Field]
        }
      ]
    });
    
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    const submissions = await Submission.findAll({
      where: { formId },
      order: [['createdAt', 'DESC']]
    });

    const workbook = new ExcelJS.Workbook();
    const worksheet = workbook.addWorksheet('Submissions');

    // Define columns
    const columns = [
      { header: 'Submission ID', key: 'id', width: 36 },
      { header: 'Timestamp', key: 'createdAt', width: 25 },
    ];

    // Flatten all fields to add as columns
    const allFields = [];
    form.Sections.forEach(section => {
      section.Fields.forEach(field => {
        allFields.push(field);
        columns.push({ 
          header: `${section.title ? section.title + ' - ' : ''}${field.label}`, 
          key: field.id, 
          width: 30 
        });
      });
    });

    worksheet.columns = columns;

    // Add rows
    submissions.forEach(sub => {
      const rowData = {
        id: sub.id,
        createdAt: sub.createdAt ? (typeof sub.createdAt === 'string' ? new Date(sub.createdAt).toISOString() : sub.createdAt.toISOString()) : new Date().toISOString(),
      };
      
      let submissionData = sub.data;
      if (typeof submissionData === 'string') {
        try {
          submissionData = JSON.parse(submissionData);
        } catch (e) {
          submissionData = {};
        }
      }
      submissionData = submissionData || {};
      
      // Map submission data to field IDs
      allFields.forEach(field => {
        let value = submissionData[field.id];
        if (value) {
          let parsed = null;
          if (typeof value === 'string') {
            try {
              parsed = JSON.parse(value);
            } catch (e) {
              // Keep as simple text
            }
          } else if (typeof value === 'object') {
            parsed = value;
          }

          if (parsed && typeof parsed === 'object') {
            if (Array.isArray(parsed)) {
              const isFileList = parsed.length > 0 && parsed[0] && typeof parsed[0] === 'object' && parsed[0].name && parsed[0].path;
              if (isFileList) {
                value = parsed.map(fileItem => {
                  const diskName = path.basename(fileItem.path);
                  return `${fileItem.name} [Stored as: ${diskName}]`;
                }).join(', ');
              } else {
                value = JSON.stringify(parsed);
              }
            } else if (parsed.name && parsed.path) {
              const diskName = path.basename(parsed.path);
              value = `${parsed.name} [Stored as: ${diskName}]`;
            } else {
              value = JSON.stringify(parsed);
            }
          } else if (typeof value === 'object' && value !== null) {
            value = JSON.stringify(value);
          }
        }
        rowData[field.id] = value || '';
      });
      
      worksheet.addRow(rowData);
    });

    // Style header row
    worksheet.getRow(1).font = { bold: true };
    worksheet.getRow(1).fill = {
      type: 'pattern',
      pattern: 'solid',
      fgColor: { argb: 'FFE0E0E0' }
    };

    // Initialize ZIP Archive
    const zip = new AdmZip();

    // Write workbook to buffer and add to ZIP
    const excelBuffer = await workbook.xlsx.writeBuffer();
    zip.addFile('Submissions_Report.xlsx', excelBuffer);

    // Track added filenames to avoid duplicates
    const addedFiles = new Set();

    // Scan all submissions and add physical file uploads to ZIP
    submissions.forEach(sub => {
      let submissionData = sub.data;
      if (typeof submissionData === 'string') {
        try {
          submissionData = JSON.parse(submissionData);
        } catch (e) {
          submissionData = {};
        }
      }
      submissionData = submissionData || {};

      allFields.forEach(field => {
        const value = submissionData[field.id];
        if (value) {
          let parsed = null;
          if (typeof value === 'string') {
            try {
              parsed = JSON.parse(value);
            } catch (e) {
              // skip
            }
          } else if (typeof value === 'object') {
            parsed = value;
          }

          if (parsed && typeof parsed === 'object') {
            const processFile = (fileItem) => {
              if (fileItem && fileItem.path) {
                const diskName = path.basename(fileItem.path);
                // Resolve physical path relative to server storage folder
                const physicalPath = path.join(__dirname, '..', 'uploads', 'submissions', diskName);
                
                if (fs.existsSync(physicalPath)) {
                  if (!addedFiles.has(diskName)) {
                    zip.addLocalFile(physicalPath, 'uploaded_documents');
                    addedFiles.add(diskName);
                  }
                } else {
                  console.warn(`Physical file not found on server disk: ${physicalPath}`);
                }
              }
            };

            if (Array.isArray(parsed)) {
              parsed.forEach(processFile);
            } else {
              processFile(parsed);
            }
          }
        }
      });
    });

    // Generate ZIP buffer and write response
    const zipBuffer = zip.toBuffer();

    res.setHeader('Content-Type', 'application/zip');
    res.setHeader('Content-Disposition', `attachment; filename="export_${form.title.replace(/\s+/g, '_')}_${new Date().toISOString().split('T')[0]}.zip"`);
    res.send(zipBuffer);
  } catch (error) {
    console.error('Export error:', error);
    res.status(500).json({ error: error.message });
  }
};

module.exports = {
  submitForm,
  getSubmissions,
  exportSubmissions
};