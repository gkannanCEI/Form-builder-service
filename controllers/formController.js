const { Form, Section, Field, AccessCode, Submission, sequelize } = require('../models');
const crypto = require('crypto');
const { syncPublishedFormToGms, assignFormToFundingRound, FundingRoundNotFoundError } = require('../services/gmsSyncService');

/**
 * Compares a form/submission owner id against the authenticated user id.
 *
 * Form/Section/Field now live in the `grants-dpp` database while the JWT's
 * `req.user.id` originates from that same database's `users` table, but
 * PostgreSQL BIGINT columns are returned by the driver as strings (to avoid
 * JS number precision loss) while the JWT payload may carry a numeric or
 * string id depending on how it was signed. Always compare as strings to
 * avoid subtle type-mismatch bugs (e.g. 5 !== "5").
 */
const isOwner = (ownerId, userId) => String(ownerId) === String(userId);

// Helper to sync structure to normalized models
const syncFormStructure = async (formId, structure, validationRules = [], formTitle = '') => {
  if (!structure || !structure.sections) return { structure, validationRules };

  const idMap = {};
  const updatedSections = [];
  const updatedRules = JSON.parse(JSON.stringify(validationRules));

  // Helper to generate URL-friendly slugs
  const generateSlug = (text) => {
    return text
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '_')
      .replace(/^_+|_+$/g, '');
  };

  const formSlug = generateSlug(formTitle || 'form');

  // Sections/Fields live in the `grants-dpp` connection (Form.sequelize),
  // so the transaction must be opened on that connection, not the
  // primary `forms_db` `sequelize` import.
  const transaction = await Form.sequelize.transaction();
  try {
    // Delete existing sections (will cascade delete fields)
    await Section.destroy({ where: { formId }, transaction });

    for (let sIndex = 0; sIndex < structure.sections.length; sIndex++) {
      const s = structure.sections[sIndex];
      // Generate UUID if not present (to keep consistency between JSONB and models)
      const originalId = s.id;
      const sectionId = (originalId && String(originalId).length === 36) ? originalId : crypto.randomUUID();
      if (originalId) idMap[originalId] = sectionId;

      // Generate path for the section. The Angular gms client sends the
      // section name as `name` (see FormSection in
      // form-builder-forms.service.ts), while `title` is also accepted for
      // any client that uses that key instead. Accepting either here matters
      // because the auto-generated fallback path (used whenever the user
      // leaves the Path field blank) is derived from this display name — if
      // it were only ever undefined, every blank-path section would silently
      // fall back to a meaningless "section_N" slug instead of the real name.
      const sectionDisplayName = s.title || s.name || `Section ${sIndex + 1}`;
      const sectionSlug = generateSlug(sectionDisplayName);
      const sectionPath = s.path && String(s.path).trim().length > 0
        ? String(s.path).trim().replace(/^\/+/, '')
        : `${formSlug}/${sectionSlug}`;

      const section = await Section.create({
        id: sectionId,
        title: sectionDisplayName,
        order: sIndex,
        logic: s.logic || {},
        formId
      }, { transaction });

      const updatedFields = [];
      if (s.fields && Array.isArray(s.fields)) {
        for (let fIndex = 0; fIndex < s.fields.length; fIndex++) {
          const f = s.fields[fIndex];
          const originalFieldId = f.id;
          const fieldId = (originalFieldId && String(originalFieldId).length === 36) ? originalFieldId : crypto.randomUUID();
          if (originalFieldId) idMap[originalFieldId] = fieldId;

          await Field.create({
            id: fieldId,
            label: f.label || 'Untitled Field',
            type: f.type || 'text',
            required: !!f.required,
            options: f.options || {},
            validation: f.validation || {},
            order: fIndex,
            sectionId: section.id,
            isSupplement: !!f.isSupplement
          }, { transaction });

          updatedFields.push({ ...f, id: fieldId, isSupplement: !!f.isSupplement });
        }
      }
      updatedSections.push({ ...s, id: sectionId, title: sectionDisplayName, path: sectionPath, fields: updatedFields });
    }

    // Update section dependencies in structure logic, and per-field visibilityRules
    updatedSections.forEach(s => {
      if (s.logic && s.logic.dependsOnSection) {
        s.logic.dependsOnSection = idMap[s.logic.dependsOnSection] || s.logic.dependsOnSection;
      }

      if (s.fields && Array.isArray(s.fields)) {
        s.fields.forEach(f => {
          if (f.visibilityRules && Array.isArray(f.visibilityRules)) {
            f.visibilityRules.forEach(rule => {
              if (rule && rule.field && idMap[rule.field]) {
                rule.field = idMap[rule.field];
              }
            });
          }
        });
      }
    });
    // Update validation rules with new field IDs
    updatedRules.forEach(rule => {
      if (idMap[rule.field]) {
        rule.field = idMap[rule.field];
      }
    });

    await transaction.commit();
    return {
      structure: { ...structure, sections: updatedSections },
      validationRules: updatedRules
    };
  } catch (error) {
    await transaction.rollback();
    console.error('Failed to sync form structure:', error);
    throw error;
  }
};

/**
 * Attaches `AccessCodes` (array) and `submissionCount` (number) to each
 * plain form object, matching the exact shape the client previously
 * received via Sequelize `include`. This must be done with manual queries
 * because Form (grants-dpp) and AccessCode/Submission (forms_db) now live
 * on separate database connections — Postgres cannot JOIN across databases.
 */
const attachAccessCodesAndSubmissionCounts = async (forms) => {
  const formIds = forms.map(f => f.id);
  if (formIds.length === 0) return forms;

  const { Op } = require('sequelize');
  const [accessCodes, submissionCounts] = await Promise.all([
    AccessCode.findAll({
      where: { formId: { [Op.in]: formIds } },
      attributes: ['code', 'expiresAt', 'formId']
    }),
    Submission.findAll({
      where: { formId: { [Op.in]: formIds } },
      attributes: ['formId', [sequelize.fn('COUNT', sequelize.col('id')), 'count']],
      group: ['formId']
    })
  ]);

  const codesByForm = new Map();
  accessCodes.forEach(ac => {
    const list = codesByForm.get(ac.formId) || [];
    list.push({ code: ac.code, expiresAt: ac.expiresAt });
    codesByForm.set(ac.formId, list);
  });

  const countByForm = new Map();
  submissionCounts.forEach(row => {
    countByForm.set(row.formId, Number(row.get('count')) || 0);
  });

  return forms.map(form => ({
    ...form,
    AccessCodes: codesByForm.get(form.id) || [],
    submissionCount: countByForm.get(form.id) || 0
  }));
};

const createForm = async (req, res) => {
  try {
    const { title, description, structure, validationRules, overrideCodes } = req.body;

    // Check for duplicate form title under the same creator
    const existing = await Form.findOne({ where: { title, creatorId: req.user.id } });
    if (existing) {
      return res.status(409).json({ message: `A form with the name "${title}" already exists.` });
    }

    let form = await Form.create({
      title,
      description,
      structure: structure || { sections: [] },
      validationRules: validationRules || [],
      overrideCodes: overrideCodes || [],
      creatorId: req.user.id
    });

    if (structure) {
      const synced = await syncFormStructure(form.id, structure, validationRules || [], title);
      form.structure = synced.structure;
      form.validationRules = synced.validationRules;
      await form.save();
    }

    res.status(201).json(form);
  } catch (error) {
    console.error('Error creating form:', error);
    res.status(500).json({ error: error.message });
  }
};

const getForms = async (req, res) => {
  try {
    const forms = await Form.findAll({
      where: { creatorId: req.user.id },
      order: [['createdAt', 'DESC']]
    });

    const plainForms = forms.map(f => f.toJSON());
    const enriched = await attachAccessCodesAndSubmissionCounts(plainForms);
    res.json(enriched);
  } catch (error) {
    console.error('Error fetching forms:', error);
    res.status(500).json({ error: error.message });
  }
};

const getFormById = async (req, res) => {
  try {
    const form = await Form.findByPk(req.params.id, {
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
    if (!form) return res.status(404).json({ message: 'Form not found' });

    // Access control: Allow if published OR if user is the creator
    const isCreator = req.user && isOwner(form.creatorId, req.user.id);
    if (form.status !== 'published' && !isCreator) {
      return res.status(403).json({ message: 'Unauthorized access to this form' });
    }

    // AccessCode lives in forms_db (separate connection) — attach manually.
    const accessCodes = await AccessCode.findAll({
      where: { formId: form.id },
      attributes: ['code', 'expiresAt']
    });

    const result = form.toJSON();
    result.AccessCodes = accessCodes.map(ac => ({ code: ac.code, expiresAt: ac.expiresAt }));

    res.json(result);
  } catch (error) {
    console.error('Error fetching form:', error);
    res.status(500).json({ error: error.message });
  }
};

const updateForm = async (req, res) => {
  try {
    const { title, description, structure, validationRules, overrideCodes } = req.body;
    const form = await Form.findByPk(req.params.id);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    // Check for duplicate title if the title is being changed
    if (title && title !== form.title) {
      const existing = await Form.findOne({ where: { title, creatorId: req.user.id } });
      if (existing && existing.id !== form.id) {
        return res.status(409).json({ message: `A form with the name "${title}" already exists.` });
      }
    }

    form.title = title || form.title;
    form.description = description !== undefined ? description : form.description;
    form.overrideCodes = overrideCodes || form.overrideCodes;

    if (structure) {
      const synced = await syncFormStructure(form.id, structure, validationRules || form.validationRules, title || form.title);
      form.structure = synced.structure;
      form.validationRules = synced.validationRules;
    } else if (validationRules) {
      // Update validation rules even if structure didn't change
      form.validationRules = validationRules;
    }

    await form.save();

    // Return the updated form with the structure as source of truth
    res.json(form);
  } catch (error) {
    console.error('Error updating form:', error);
    res.status(500).json({ error: error.message });
  }
};

const deleteForm = async (req, res) => {
  try {
    const form = await Form.findByPk(req.params.id);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    await form.destroy();
    res.json({ message: 'Form deleted successfully' });
  } catch (error) {
    console.error('Error deleting form:', error);
    res.status(500).json({ error: error.message });
  }
};

const publishForm = async (req, res) => {
  try {
    const form = await Form.findByPk(req.params.id);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    form.status = 'published';
    form.screenBuilderStatus = 'ACTIVE';
    await form.save();

    // Check if an access code already exists
    let accessCode = await AccessCode.findOne({ where: { formId: form.id } });
    if (!accessCode) {
      const code = crypto.randomBytes(4).toString('hex').toUpperCase();
      // Drop FK constraint if it exists (cross-database reference can't use FK)
      try {
        await sequelize.query(
          `ALTER TABLE "AccessCodes" DROP CONSTRAINT IF EXISTS "AccessCodes_formId_fkey"`
        );
      } catch (fkErr) {
        // Ignore — constraint may already be gone
      }
      accessCode = await AccessCode.create({
        code,
        formId: form.id
      });
    }

    // Convert the published form's sections/fields into GMS's relational
    // admin-configuration tables (gms_page, gms_round_page, gms_question,
    // gms_question_option, gms_round_page_question) so it immediately shows
    // up as a configured page in GMS. This is best-effort: a failure here
    // must never block the form from being marked published, since the
    // access code has already been issued to the requester.
    let gmsSync;
    try {
      gmsSync = await syncPublishedFormToGms(form);
      if (gmsSync.warnings.length > 0) {
        console.warn(`GMS sync warnings for form ${form.id}:`, gmsSync.warnings);
      }
    } catch (syncError) {
      console.error(`Failed to sync form ${form.id} to GMS:`, syncError);
      gmsSync = { error: 'GMS sync failed; form was published but questions were not propagated to GMS.' };
    }

    res.json({ form, accessCode, gmsSync });
  } catch (error) {
    console.error('Error publishing form:', error);
    res.status(500).json({ error: error.message });
  }
};

/**
 * Assigns an already-published form to a real funding round, chosen by a
 * Program Admin from the GMS dashboard's "Assign Funding Round" action.
 *
 * Reuses the exact same gms_page / gms_question rows created at publish
 * time (matched by path / label+type — never duplicated), and creates (or
 * reuses) a gms_round_page anchored to the given funding round, with a
 * fresh set of gms_round_page_question placements.
 *
 * Body: { programRoundId: number }
 */
const assignFormToRound = async (req, res) => {
  try {
    const { programRoundId } = req.body;
    console.log("body", req.body);
    if (programRoundId === undefined || programRoundId === null || programRoundId === '') {
      return res.status(400).json({ message: 'programRoundId is required.' });
    }
    if (!Number.isFinite(Number(programRoundId)) || Number(programRoundId) <= 0) {
      return res.status(400).json({ message: 'programRoundId must be a positive number.' });
    }

    const form = await Form.findByPk(req.params.id);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });
    if (form.status !== 'published') {
      return res.status(409).json({ message: 'Only published forms can be assigned to a funding round. Publish the form first.' });
    }

    // A funding round can only be assigned to one form at a time.
    const existingForm = await Form.findOne({
      where: { fundingRoundId: String(programRoundId) }
    });
    if (existingForm && existingForm.id !== form.id) {
      return res.status(409).json({
        message: `This round is already assigned to "${existingForm.title}".`
      });
    }

    const gmsSync = await assignFormToFundingRound(form, programRoundId);
    if (gmsSync.warnings.length > 0) {
      console.warn(`GMS round-assignment warnings for form ${form.id} -> round ${programRoundId}:`, gmsSync.warnings);
    }

    // Persist the funding round assignment on the Form model itself so that
    // subsequent GET /forms responses reflect the assigned round (used by
    // the Program Admin dashboard to show "Form is Live" state, etc.).
    form.fundingRoundId = String(programRoundId);
    form.changed('fundingRoundId', true);
    await form.save();

    res.json({ formId: form.id, programRoundId: Number(programRoundId), gmsSync });
  } catch (error) {
    if (error instanceof FundingRoundNotFoundError) {
      return res.status(404).json({ message: error.message });
    }
    console.error('Error assigning form to funding round:', error);
    res.status(500).json({ error: error.message });
  }
};

// Section handlers
const addSection = async (req, res) => {
  try {
    const { title, order, logic } = req.body;
    const formId = req.params.formId;

    const form = await Form.findByPk(formId);
    if (!form) return res.status(404).json({ message: 'Form not found' });
    if (!isOwner(form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    const section = await Section.create({ title, order, logic, formId });
    res.status(201).json(section);
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

// Field handlers
const addField = async (req, res) => {
  try {
    const { label, type, required, options, validation, order } = req.body;
    const sectionId = req.params.sectionId;

    // Section and Form share the `grants-dpp` connection, so this include
    // still works as a real SQL JOIN.
    const section = await Section.findByPk(sectionId, { include: [Form] });
    if (!section) return res.status(404).json({ message: 'Section not found' });
    if (!isOwner(section.Form.creatorId, req.user.id)) return res.status(403).json({ message: 'Unauthorized' });

    const field = await Field.create({ label, type, required, options, validation, order, sectionId });
    res.status(201).json(field);
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

const verifyFormAccess = async (req, res) => {
  try {
    const { id } = req.params;
    const { code } = req.body;

    const accessCode = await AccessCode.findOne({ where: { code, formId: id } });
    if (!accessCode) return res.status(403).json({ message: 'Invalid access code' });
    if (accessCode.expiresAt && new Date(accessCode.expiresAt) < new Date()) {
      return res.status(403).json({ message: 'Access code has expired' });
    }

    res.json({ valid: true });
  } catch (error) {
    res.status(500).json({ error: error.message });
  }
};

const assignRound = async (req, res) => {
  try {
    const { fundingRoundId } = req.body;
    const form = await Form.findByPk(req.params.id);
    if (!form) return res.status(404).json({ message: 'Form not found' });

    form.fundingRoundId = fundingRoundId || null;
    form.changed('fundingRoundId', true);
    await form.save();

    res.json({ message: 'Funding round assigned successfully', form });
  } catch (error) {
    console.error('Error assigning funding round:', error);
    res.status(500).json({ error: error.message });
  }
};

module.exports = {
  createForm,
  getForms,
  getFormById,
  updateForm,
  deleteForm,
  publishForm,
  assignFormToRound,
  addSection,
  addField,
  verifyFormAccess,
  syncFormStructure,
  isOwner,
  assignRound
};