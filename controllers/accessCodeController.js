const { AccessCode, Form, Section, Field } = require('../models');
const { isOwner } = require('./formController');
const crypto = require('crypto');

const generateAccessCode = async (req, res) => {
  try {
    const { formId, expiresAt } = req.body;
    const form = await Form.findByPk(formId);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    const code = crypto.randomBytes(4).toString('hex').toUpperCase();
    const accessCode = await AccessCode.create({
      code,
      expiresAt,
      formId
    });
    res.status(201).json(accessCode);
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

const validateAccessCode = async (req, res) => {
  try {
    const { code } = req.params;
    const accessCode = await AccessCode.findOne({ where: { code } });

    if (!accessCode) return res.status(404).json({ message: 'Invalid access code' });
    if (accessCode.expiresAt && new Date(accessCode.expiresAt) < new Date()) {
      return res.status(400).json({ message: 'Access code expired' });
    }

    // AccessCode (forms_db) and Form/Section/Field (grants-dpp) now live on
    // separate database connections, so this must be a manual lookup rather
    // than a Sequelize `include` (Postgres cannot JOIN across databases).
    const form = await Form.findByPk(accessCode.formId, {
      include: [
        {
          model: Section,
          include: [Field]
        }
      ],
      order: [
        [Section, 'order', 'ASC'],
        [Section, Field, 'order', 'ASC']
      ]
    });

    if (!form) return res.status(404).json({ message: 'Form associated with this access code no longer exists' });

    res.json({ valid: true, form });
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

module.exports = {
  generateAccessCode,
  validateAccessCode
};
