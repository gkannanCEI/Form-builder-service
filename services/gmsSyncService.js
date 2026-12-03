/**
 * gmsSyncService.js
 * ─────────────────────────────────────────────────────────────────────────────
 * Converts a published Form's JSON structure (sections/fields) into the
 * relational GMS admin-configuration tables (`gms_page`, `gms_round_page`,
 * `gms_question`, `gms_question_option`, `gms_round_page_question`) that
 * live in the same `grants-dpp` database (see models/grantsDb.js).
 *
 * This lets a form built in the AI Form Builder immediately show up as a
 * configured page/question set inside GMS, without an admin having to
 * manually re-create every question through the GMS question management UI.
 *
 * Two entry points share the same underlying page/question sync logic:
 *
 *  - `syncPublishedFormToGms(form)` — runs once on publish. Anchors the
 *    resulting `gms_round_page` rows to `program_round_id = NULL` (a
 *    "draft" placeholder, since no real funding round is known yet).
 *
 *  - `assignFormToFundingRound(form, programRoundId)` — runs when a
 *    Program Admin picks a real funding round for an already-published
 *    form from the GMS dashboard. Re-uses the exact same gms_page /
 *    gms_question rows (found by path / label+type, never duplicated),
 *    but creates a NEW `gms_round_page` anchored to the real round (if one
 *    doesn't already exist for that round+page) and always inserts fresh
 *    `gms_round_page_question` placements — so the round now has its own
 *    question layout, independent of the draft anchor's.
 *
 * IMPORTANT — this module intentionally uses raw parameterized SQL via the
 * `grantsSequelize` connection instead of Sequelize models, because the
 * gms_* tables are owned/managed by the Spring Boot/Flyway side of the
 * platform (see gms/spring-boot-server/.../db/root-migration/V100 and V101).
 * Defining Sequelize models for them here would risk `sequelize.sync()`
 * drifting the schema out from under Flyway's migrations.
 *
 * All work for a single sync run happens inside one DB transaction so that
 * a partial failure (e.g. mid-way through a large form) never leaves
 * orphaned pages/questions/placements behind.
 * ─────────────────────────────────────────────────────────────────────────────
 */

const { QueryTypes } = require('sequelize');
const grantsSequelize = require('../models/grantsDb');

/**
 * `gms_round_page.program_round_id` sentinel for "no real funding round
 * assigned yet". The live `grants-dpp` database has a foreign key
 * (`fk_round_page_funding_round`) on this column referencing
 * `funding_rounds(id)` — this FK exists directly on the database and is
 * NOT captured in any tracked Flyway migration file, so a fake numeric
 * anchor like `0` fails with a FK violation (confirmed: `funding_rounds`
 * has no row with id=0; its IDs start at 1). Since the column is nullable
 * and the constraint uses default MATCH SIMPLE semantics, PostgreSQL never
 * enforces a foreign key when the referencing column is NULL — so `NULL`
 * is used here as the "draft, no round yet" anchor instead. A real Program
 * Admin later assigns a real round via `assignFormToFundingRound` below.
 */
const DRAFT_ANCHOR_PROGRAM_ROUND_ID = null;

/**
 * The fixed set of GMS `gms_question.question_type` values this converter
 * will pass through as-is (uppercased). Any `field.type` that doesn't
 * uppercase to one of these falls back to the generic "TEXT" type, per the
 * conversion spec.
 */
const VALID_QUESTION_TYPES = new Set([
  'TEXT_AREA',
  'WHOLE_NUMBER',
  'DECIMAL',
  'CURRENCY',
  'PHONE',
  'ZIP_CODE',
  'DATE',
  'SELECT_ONE',
  'SELECT_MULTI',
  'ADDRESS',
  'ATTACHMENT',
  'LABEL',
  'RADIO_YES_NO',
]);

const DEFAULT_QUESTION_TYPE = 'TEXT';
const TARGET_TABLE = 'gms_application_data';
const TARGET_COLUMN = 'value_text';
const PLACEMENT_COLUMN_SPAN = 6;
const PLACEMENT_LABEL_POSITION = 'ABOVE';

/**
 * Thrown by `assignFormToFundingRound` when the caller-supplied
 * `programRoundId` does not correspond to an existing `funding_rounds`
 * row. Kept as a distinct, named error (rather than letting the raw
 * Postgres FK-violation bubble up) so the controller can map this to a
 * clean 404 instead of a generic 500.
 */
class FundingRoundNotFoundError extends Error {
  constructor(programRoundId) {
    super(`Funding round ${programRoundId} does not exist.`);
    this.name = 'FundingRoundNotFoundError';
    this.code = 'FUNDING_ROUND_NOT_FOUND';
  }
}

/**
 * Strips a leading "/" and surrounding whitespace so lookups against
 * `gms_page.path` are consistent regardless of how the client stored it
 * (e.g. "/application/personal-info" and "application/personal-info"
 * are treated as the same page).
 *
 * @param {string|undefined} rawPath - section.path from the form structure
 * @param {string|undefined} fallback - used if rawPath is missing/blank
 * @returns {string} normalized path, or '' if nothing usable was provided
 */
function normalizePath(rawPath, fallback) {
  const trimmedRaw = (rawPath || '').toString().trim();
  const value = trimmedRaw || (fallback || '').toString().trim();
  return value.replace(/^\/+/, '');
}

/**
 * Uppercases field.type and validates it against the known GMS question
 * type vocabulary, falling back to "TEXT" for anything unrecognized
 * (including the many free-form types the AI Form Builder currently
 * supports, e.g. "textarea", "dropdown", "file_upload").
 *
 * @param {string|undefined} type - field.type from the form structure
 * @returns {string} a valid gms_question.question_type value
 */
function normalizeQuestionType(type) {
  const upper = (type || '').toString().trim().toUpperCase();
  return VALID_QUESTION_TYPES.has(upper) ? upper : DEFAULT_QUESTION_TYPE;
}

/**
 * Converts a human-readable option label into a machine-safe option value
 * (lowercase, non-alphanumerics collapsed to underscores, trimmed).
 * e.g. "Small Business" -> "small_business"
 *
 * @param {string} label
 * @returns {string}
 */
function slugifyOptionValue(label) {
  return (label || '')
    .toString()
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '');
}

/**
 * Coerces a validation bound (min/max/minLength/maxLength) into the string
 * form expected by gms_round_page_question.min_value/max_value (VARCHAR),
 * returning null for anything absent/blank.
 *
 * @param {*} value
 * @returns {string|null}
 */
function toBoundString(value) {
  if (value === undefined || value === null || value === '') return null;
  return String(value);
}

/**
 * Finds an active gms_page by path, or creates it.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {string} path - normalized page path
 * @param {string} pageName
 * @returns {Promise<{pageId: number, created: boolean}>}
 */
async function findOrCreatePage(transaction, path, pageName) {
  const existing = await grantsSequelize.query(
    `SELECT id FROM gms_page WHERE path = :path AND active = true LIMIT 1`,
    { replacements: { path }, type: QueryTypes.SELECT, transaction }
  );
  if (existing.length > 0) {
    return { pageId: existing[0].id, created: false };
  }

  const inserted = await grantsSequelize.query(
    `INSERT INTO gms_page (page_name, path, active, created_at, updated_at)
     VALUES (:pageName, :path, true, NOW(), NOW())
     RETURNING id`,
    { replacements: { pageName, path }, type: QueryTypes.SELECT, transaction }
  );
  return { pageId: inserted[0].id, created: true };
}

/**
 * Looks up an existing `funding_rounds` row by id inside the given
 * transaction. Used by `assignFormToFundingRound` to fail fast with a
 * clean, distinguishable error instead of letting an FK violation bubble
 * up as a generic 500 from the later `gms_round_page` insert.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {number} programRoundId
 * @returns {Promise<boolean>} true if the round exists
 */
async function fundingRoundExists(transaction, programRoundId) {
  const rows = await grantsSequelize.query(
    `SELECT id FROM funding_rounds WHERE id = :programRoundId LIMIT 1`,
    { replacements: { programRoundId }, type: QueryTypes.SELECT, transaction }
  );
  return rows.length > 0;
}

/**
 * Finds the gms_round_page anchor for a given page and program_round_id
 * (which may be `null` for the draft anchor, or a real funding round id),
 * or creates it. Standard SQL comparison (`= NULL`) never matches, so the
 * lookup explicitly switches between `IS NULL` and `= :programRoundId`
 * depending on whether a real round id was supplied.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {number} pageId
 * @param {number|null} programRoundId - null for the draft anchor, otherwise a real funding_rounds.id
 * @returns {Promise<number>} round_page_id
 */
async function findOrCreateRoundPage(transaction, pageId, programRoundId) {
  const roundIdFilter = programRoundId === null || programRoundId === undefined
    ? 'program_round_id IS NULL'
    : 'program_round_id = :programRoundId';

  const existing = await grantsSequelize.query(
    `SELECT id FROM gms_round_page WHERE ${roundIdFilter} AND page_id = :pageId LIMIT 1`,
    { replacements: { pageId, programRoundId }, type: QueryTypes.SELECT, transaction }
  );
  if (existing.length > 0) return existing[0].id;

  const inserted = await grantsSequelize.query(
    `INSERT INTO gms_round_page (program_round_id, round_id, page_id, display_order, active)
     VALUES (:programRoundId, :programRoundId, :pageId, 0, true)
     RETURNING id`,
    { replacements: { programRoundId, pageId }, type: QueryTypes.SELECT, transaction }
  );
  return inserted[0].id;
}

/**
 * Finds an active gms_question with the same label + question_type, or
 * creates a new one. When creating, also back-fills validation_regex if
 * the field defines one and the (newly created) question doesn't have one
 * yet.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {object} field - {id, label, type, required, validation}
 * @param {string} questionType - normalized question type
 * @returns {Promise<{questionId: number, created: boolean}>}
 */
async function findOrCreateQuestion(transaction, field, questionType) {
  const label = (field.label || 'Untitled Field').toString();

  const existing = await grantsSequelize.query(
    `SELECT id, validation_regex FROM gms_question
     WHERE label = :label AND question_type = :questionType AND active = true
     LIMIT 1`,
    { replacements: { label, questionType }, type: QueryTypes.SELECT, transaction }
  );

  let questionId;
  let existingRegex;
  let created = false;

  if (existing.length > 0) {
    questionId = existing[0].id;
    existingRegex = existing[0].validation_regex;
  } else {
    const inserted = await grantsSequelize.query(
      `INSERT INTO gms_question
         (question_type, label, required, target_table, target_column, external_id, active, created_at, updated_at)
       VALUES
         (:questionType, :label, :required, :targetTable, :targetColumn, :externalId, true, NOW(), NOW())
       RETURNING id, validation_regex`,
      {
        replacements: {
          questionType,
          label,
          required: !!field.required,
          targetTable: TARGET_TABLE,
          targetColumn: TARGET_COLUMN,
          externalId: field.id ? String(field.id) : null,
        },
        type: QueryTypes.SELECT,
        transaction,
      }
    );
    questionId = inserted[0].id;
    existingRegex = inserted[0].validation_regex;
    created = true;
  }

  const regex = field.validation && field.validation.regex ? String(field.validation.regex) : null;
  if (regex && !existingRegex) {
    await grantsSequelize.query(
      `UPDATE gms_question SET validation_regex = :regex, updated_at = NOW() WHERE id = :questionId`,
      { replacements: { regex, questionId }, type: QueryTypes.UPDATE, transaction }
    );
  }

  return { questionId, created };
}

/**
 * Seeds gms_question_option rows for a freshly-created question.
 *
 * Deliberately only called when `created === true` for the question: if an
 * existing active question is being reused, it already has its options
 * from when it was first created, so re-inserting Yes/No or the field's
 * option list on every sync run would create duplicate options. This
 * safeguard isn't explicitly called out in the conversion spec's duplicate
 * table, but is necessary for correctness.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {number} questionId
 * @param {string} questionType
 * @param {object} field - {options}
 */
async function createOptionsForNewQuestion(transaction, questionId, questionType, field) {
  if (questionType === 'RADIO_YES_NO') {
    await grantsSequelize.query(
      `INSERT INTO gms_question_option (question_id, option_label, option_value, display_order, active)
       VALUES (:questionId, 'Yes', 'Yes', 1, true), (:questionId, 'No', 'No', 2, true)`,
      { replacements: { questionId }, type: QueryTypes.INSERT, transaction }
    );
    return;
  }

  if (questionType === 'SELECT_ONE' || questionType === 'SELECT_MULTI') {
    const options = Array.isArray(field.options) ? field.options : [];
    for (let i = 0; i < options.length; i++) {
      const optionLabel = (options[i] || '').toString().trim();
      if (!optionLabel) continue;
      const optionValue = slugifyOptionValue(optionLabel);
      await grantsSequelize.query(
        `INSERT INTO gms_question_option (question_id, option_label, option_value, display_order, active)
         VALUES (:questionId, :optionLabel, :optionValue, :displayOrder, true)`,
        {
          replacements: { questionId, optionLabel, optionValue, displayOrder: i + 1 },
          type: QueryTypes.INSERT,
          transaction,
        }
      );
    }
  }
}

/**
 * Inserts a new gms_round_page_question placement. Per the conversion
 * spec, placements are never reused/deduplicated — every sync run adds a
 * fresh placement row for each field.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {number} roundPageId
 * @param {number} questionId
 * @param {number} displayOrder
 * @param {object} validation - {min, max, minLength, maxLength}
 */
async function createPlacement(transaction, roundPageId, questionId, displayOrder, validation, isReviewerQuestion) {
  const minValue = toBoundString(validation.min ?? validation.minLength);
  const maxValue = toBoundString(validation.max ?? validation.maxLength);

  await grantsSequelize.query(
    `INSERT INTO gms_round_page_question
       (round_page_id, question_id, display_order, column_span, label_position, excluded, readonly, min_value, max_value, is_active,is_reviewer_question, created_at, updated_at)
     VALUES
       (:roundPageId, :questionId, :displayOrder, :columnSpan, :labelPosition, false, false, :minValue, :maxValue, true, :isReviewerQuestion, NOW(), NOW())`,
    {
      replacements: {
        roundPageId,
        questionId,
        displayOrder,
        columnSpan: PLACEMENT_COLUMN_SPAN,
        labelPosition: PLACEMENT_LABEL_POSITION,
        minValue,
        maxValue,
        isReviewerQuestion: !!isReviewerQuestion,
      },
      type: QueryTypes.INSERT,
      transaction,
    }
  );
}

/**
 * Shared core: converts a form's structure into gms_page / gms_question /
 * gms_round_page / gms_round_page_question rows, anchoring every resulting
 * gms_round_page at `programRoundId` (either `null` for the draft anchor,
 * or a real `funding_rounds.id`). Runs entirely inside the given
 * transaction — callers are responsible for commit/rollback.
 *
 * @param {import('sequelize').Transaction} transaction
 * @param {{structure?: {sections?: Array}}} form
 * @param {number|null} programRoundId
 * @returns {Promise<{
 *   pagesCreated: number, pagesReused: number,
 *   questionsCreated: number, questionsReused: number,
 *   placementsCreated: number, warnings: string[]
 * }>}
 */
async function syncSectionsIntoRound(transaction, form, programRoundId) {
  const sections = form && form.structure && Array.isArray(form.structure.sections)
    ? form.structure.sections
    : [];

  const summary = {
    pagesCreated: 0,
    pagesReused: 0,
    questionsCreated: 0,
    questionsReused: 0,
    placementsCreated: 0,
    warnings: [],
  };

  if (sections.length === 0) {
    summary.warnings.push('Form has no sections; nothing was synced to GMS.');
    return summary;
  }

  for (let sIndex = 0; sIndex < sections.length; sIndex++) {
    const section = sections[sIndex];
    // `title` is the canonical display name persisted by syncFormStructure
    // (formController.js). `name` is accepted too in case a section made
    // it through without having been re-saved via that pipeline yet
    // (e.g. an older published form). Only if both are missing do we fall
    // back to a positional label — this must NEVER fall back to the raw
    // path, otherwise gms_page.page_name ends up identical to gms_page.path.
    const sectionDisplayName = section.title || section.name || `Section ${sIndex + 1}`;
    const pagePath = normalizePath(section.path, sectionDisplayName);
    if (!pagePath) {
      summary.warnings.push(
        `Skipped section "${sectionDisplayName}" — could not determine a page path.`
      );
      continue;
    }

    const { pageId, created: pageCreated } = await findOrCreatePage(
      transaction,
      pagePath,
      sectionDisplayName
    );
    pageCreated ? summary.pagesCreated++ : summary.pagesReused++;

    const roundPageId = await findOrCreateRoundPage(transaction, pageId, programRoundId);

    const fields = Array.isArray(section.fields) ? section.fields : [];
    for (let i = 0; i < fields.length; i++) {
      const field = fields[i];
      const questionType = normalizeQuestionType(field.type);

      const { questionId, created: questionCreated } = await findOrCreateQuestion(
        transaction,
        field,
        questionType
      );
      questionCreated ? summary.questionsCreated++ : summary.questionsReused++;

      if (questionCreated) {
        await createOptionsForNewQuestion(transaction, questionId, questionType, field);
      }

      await createPlacement(
        transaction,
        roundPageId,
        questionId,
        (i + 1) * 10,
        field.validation || {},
          !!field.isSupplement
      );
      summary.placementsCreated++;
    }
  }

  return summary;
}

/**
 * Converts a published form's structure into GMS pages/questions/
 * placements, anchored to the draft placeholder (`program_round_id IS
 * NULL`). Safe to run more than once for the same form (e.g. re-
 * publishing after edits): pages and questions are reused by
 * path/label+type respectively, while placements are always freshly
 * inserted so the current field order is reflected.
 *
 * @param {{title?: string, structure?: {sections?: Array}}} form - a Form
 *   instance/plain object with a populated `structure.sections[].fields[]`
 *   (as produced by formController.syncFormStructure)
 * @returns {Promise<object>} a summary of what was created/reused, for surfacing to the caller
 * @throws {Error} if any DB operation fails; the whole sync is rolled back
 */
async function syncPublishedFormToGms(form) {
  const transaction = await grantsSequelize.transaction();
  try {
    const summary = await syncSectionsIntoRound(transaction, form, DRAFT_ANCHOR_PROGRAM_ROUND_ID);
    await transaction.commit();
    return summary;
  } catch (error) {
    await transaction.rollback();
    throw error;
  }
}

/**
 * Assigns an already-published form to a real funding round: reuses the
 * same `gms_page` / `gms_question` rows created at publish time (found by
 * path / label+type — never duplicated), finds-or-creates a `gms_round_page`
 * anchored to the given `programRoundId` for each of the form's pages, and
 * always inserts fresh `gms_round_page_question` placements.
 *
 * Safe to call more than once for the same form+round: re-running will
 * reuse the same gms_round_page rows (so the round's page list doesn't
 * grow), while still adding a new set of placements each time — mirroring
 * `syncPublishedFormToGms`'s placement semantics.
 *
 * @param {{title?: string, structure?: {sections?: Array}}} form
 * @param {number} programRoundId - must be an existing `funding_rounds.id`
 * @returns {Promise<object>} a summary of what was created/reused
 * @throws {FundingRoundNotFoundError} if `programRoundId` doesn't exist
 * @throws {Error} if any other DB operation fails; the whole assignment is rolled back
 */
async function assignFormToFundingRound(form, programRoundId) {
  const normalizedRoundId = Number(programRoundId);
  if (!Number.isInteger(normalizedRoundId) || normalizedRoundId <= 0) {
    throw new Error('programRoundId must be a positive integer.');
  }

  const transaction = await grantsSequelize.transaction();
  try {
    const exists = await fundingRoundExists(transaction, normalizedRoundId);
    if (!exists) {
      throw new FundingRoundNotFoundError(normalizedRoundId);
    }

    const summary = await syncSectionsIntoRound(transaction, form, normalizedRoundId);
    await transaction.commit();
    return summary;
  } catch (error) {
    await transaction.rollback();
    throw error;
  }
}

module.exports = {
  syncPublishedFormToGms,
  assignFormToFundingRound,
  FundingRoundNotFoundError,
  normalizePath,
  normalizeQuestionType,
  slugifyOptionValue,
  toBoundString,
  VALID_QUESTION_TYPES,
  DRAFT_ANCHOR_PROGRAM_ROUND_ID,
};
