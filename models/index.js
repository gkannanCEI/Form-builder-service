const { Sequelize } = require('sequelize');
require('dotenv').config();

// Primary connection: `forms_db` — hosts Submissions, AccessCodes, and
// KnowledgeBase (legacy `User` table is kept only for backward compatibility
// and is no longer used by auth; see GrantsUser below).
const sequelize = new Sequelize(
  process.env.DB_NAME,
  process.env.DB_USER,
  process.env.DB_PASSWORD,
  {
    host: process.env.DB_HOST,
    port: process.env.DB_PORT,
    dialect: 'postgres',
    logging: process.env.DB_LOGGING === 'true' ? console.log : false,
  }
);

// Secondary connection: `grants-dpp` — shared with another application.
// Hosts the authoritative `users` table plus this application's
// `forms`, `sections`, and `fields` tables.
const grantsSequelize = require('./grantsDb');

const User = require('./User')(sequelize);
const GrantsUser = require('./GrantsUser')(grantsSequelize);
const Form = require('./Form')(grantsSequelize);
const Section = require('./Section')(grantsSequelize);
const Field = require('./Field')(grantsSequelize);
const Submission = require('./Submission')(sequelize);
const AccessCode = require('./AccessCode')(sequelize);
const KnowledgeBase = require('./KnowledgeBase')(sequelize);

// ------------------------------------------------------------------
// Associations WITHIN the `grants-dpp` database (same connection: OK)
// ------------------------------------------------------------------
Form.hasMany(Section, { foreignKey: 'formId', onDelete: 'CASCADE' });
Section.belongsTo(Form, { foreignKey: 'formId' });

Section.hasMany(Field, { foreignKey: 'sectionId', onDelete: 'CASCADE' });
Field.belongsTo(Section, { foreignKey: 'sectionId' });

// NOTE: GrantsUser -> Form is intentionally NOT declared as a Sequelize
// association even though both live in `grants-dpp`, because GrantsUser
// maps to a table owned/managed by another application and we do not want
// sequelize.sync() to attempt adding a foreign key constraint to it.
// `Form.creatorId` is still a plain BIGINT column referencing GrantsUser.id
// at the application level (see controllers for manual lookups).

// ------------------------------------------------------------------
// NOTE: KnowledgeBase.userId now references `grants-dpp`.users.id (BIGINT),
// not the legacy `forms_db`.User (UUID). Since GrantsUser lives on a
// different connection AND is a table owned by another application, this
// is intentionally NOT declared as a Sequelize association (same rationale
// as GrantsUser -> Form above). Resolved via manual lookups in controllers.
// ------------------------------------------------------------------
// Cross-database relationships (Form/Section/Field in `grants-dpp` vs.
// Submission/AccessCode/KnowledgeBase/GrantsUser in `forms_db`/`grants-dpp`
// on different connections) CANNOT be declared as Sequelize associations —
// PostgreSQL does not support foreign keys or JOINs across databases.
// These relationships (Form.hasMany(Submission), Form.hasMany(AccessCode),
// GrantsUser.hasMany(Form), GrantsUser.hasMany(Submission),
// GrantsUser.hasMany(KnowledgeBase)) must be resolved with two separate
// queries in application code. See controllers/formController.js,
// controllers/submissionController.js, and controllers/accessCodeController.js
// for the manual-join helpers that replace the old `include` calls.
// ------------------------------------------------------------------

module.exports = {
  sequelize,
  grantsSequelize,
  User,
  GrantsUser,
  Form,
  Section,
  Field,
  Submission,
  AccessCode,
  KnowledgeBase,
};
