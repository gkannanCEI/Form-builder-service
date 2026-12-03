const { Sequelize } = require('sequelize');
require('dotenv').config();

/**
 * Separate Sequelize connection for the "grants-dpp" database.
 *
 * This database is shared with another application. It already contains
 * a `users` table (managed externally) and will additionally host the
 * `forms`, `sections`, and `fields` tables owned by this application.
 *
 * IMPORTANT: PostgreSQL does not support foreign keys or SQL-level JOINs
 * across separate databases. Any relationship between models on this
 * connection and models on the primary `forms_db` connection (Submission,
 * AccessCode, KnowledgeBase) must be resolved with two separate queries
 * in application code — never via Sequelize `include`.
 */
const grantsSequelize = new Sequelize(
  process.env.GRANTS_DB_NAME || 'grants-dpp',
  process.env.DB_USER,
  process.env.DB_PASSWORD,
  {
    host: process.env.DB_HOST,
    port: process.env.DB_PORT,
    dialect: 'postgres',
    logging: process.env.DB_LOGGING === 'true' ? console.log : false,
  }
);

module.exports = grantsSequelize;
