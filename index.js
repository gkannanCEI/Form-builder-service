const express = require('express');
const cors = require('cors');
require('dotenv').config();
const { sequelize, grantsSequelize, Form, Section, Field } = require('./models');
const { initMilvus } = require('./services/milvus');
const authRoutes = require('./routes/authRoutes');
const formRoutes = require('./routes/formRoutes');
const submissionRoutes = require('./routes/submissionRoutes');
const accessCodeRoutes = require('./routes/accessCodeRoutes');
const kbRoutes = require('./routes/kbRoutes');
const aiRoutes = require('./routes/aiRoutes');
const fileUploadRoutes = require('./routes/fileUploadRoutes');
const path = require('path');

// Prevent Milvus gRPC connection errors from crashing the process.
// The @zilliz/milvus2-sdk-node SDK can emit unhandled rejections on connection
// failure that bypass try/catch blocks entirely.
process.on('unhandledRejection', (reason) => {
  const msg = reason?.message || String(reason);
  if (msg.includes('ECONNREFUSED') || msg.includes('UNAVAILABLE') || msg.includes('19530')) {
    console.warn('⚠️  Milvus connection error (non-fatal):', msg);
  } else {
    // Re-throw anything that isn't a Milvus connectivity issue
    console.error('Unhandled promise rejection:', reason);
    process.exit(1);
  }
});

const app = express();
const PORT = process.env.PORT || 5000;

// Middleware
app.use(cors());
app.use(express.json());

app.use('/uploads', express.static(path.join(__dirname, 'uploads')));
// Routes
app.use('/api/auth', authRoutes);
app.use('/api/forms', formRoutes);
app.use('/api/submissions', submissionRoutes);
app.use('/api/access-codes', accessCodeRoutes);
app.use('/api/kb', kbRoutes);
app.use('/api/ai', aiRoutes);
app.use('/api/files', fileUploadRoutes);

app.get('/', (req, res) => {
  res.json({ message: 'Server is running' });
});

app.get('/api/test', async (req, res) => {
  try {
    await sequelize.authenticate();
    await grantsSequelize.authenticate();
    res.json({ success: true, message: 'Database connections (forms_db and grants-dpp) have been established successfully.' });
  } catch (error) {
    res.status(500).json({ success: false, error: error.message });
  }
});

/**
 * Drops a column if it currently exists with an incompatible data type,
 * so that a subsequent sequelize.sync({ alter: true }) can recreate it
 * with the new type. This is safe only when the column holds no data that
 * must be preserved (verified empty tables before introducing this).
 * No-op (and silent) once the column already matches the expected type,
 * making this safe to run on every server startup.
 *
 * @param {import('sequelize').Sequelize} db - Sequelize connection to run the check/migration on.
 * @param {string} tableName - Exact Postgres table name (case-sensitive).
 * @param {string} columnName - Column to check/drop.
 * @param {string} incompatibleType - information_schema.columns.data_type value that should trigger the drop (e.g. 'uuid').
 */
async function dropColumnIfWrongType(db, tableName, columnName, incompatibleType) {
  const [rows] = await db.query(
    `SELECT data_type FROM information_schema.columns WHERE table_name = :tableName AND column_name = :columnName`,
    { replacements: { tableName, columnName } }
  );
  if (rows.length === 0) {
    return; // Column/table doesn't exist yet — sync will create it fresh.
  }
  if (rows[0].data_type === incompatibleType) {
    console.log(`Migrating ${tableName}.${columnName}: dropping incompatible ${incompatibleType} column before recreation as BIGINT`);
    await db.query(`ALTER TABLE "${tableName}" DROP COLUMN "${columnName}"`);
  }
}


// Initialize databases and start server
async function startServer() {
  try {
    // Connect and Sync PostgreSQL (forms_db — Submissions, AccessCodes, KnowledgeBase)
    await sequelize.authenticate();
    console.log('PostgreSQL (forms_db) connected successfully');

    // One-time guarded migration: userId columns changed from UUID to BIGINT
    // (to reference grants-dpp.users.id instead of the old forms_db.users).
    // Postgres cannot implicitly cast uuid -> bigint (unrelated types), so
    // alter:true fails outright even on empty tables. Since these columns
    // held no usable cross-referenced data under the old schema, we drop
    // and let sync recreate them as BIGINT. Guarded on current column type
    // so this is a no-op on every subsequent restart.
    await dropColumnIfWrongType(sequelize, 'Submissions', 'userId', 'uuid');
    await dropColumnIfWrongType(sequelize, 'KnowledgeBases', 'userId', 'uuid');

    await sequelize.sync({ alter: true });
    console.log('PostgreSQL (forms_db) models synchronized');

    // Connect and Sync grants-dpp (shared DB — Forms, Sections, Fields only.
    // The `users` table there is owned by another application and must
    // NEVER be synced/altered by this app.)
    await grantsSequelize.authenticate();
    console.log('PostgreSQL (grants-dpp) connected successfully');

    // Sync sequentially (not Promise.all) because Section has a FK to Form
    // and Field has a FK to Section — concurrent sync could race and fail.
    await Form.sync({ alter: true });
    await Section.sync({ alter: true });
    await Field.sync({ alter: true });
    console.log('PostgreSQL (grants-dpp) Form/Section/Field models synchronized');

    // Initialize Milvus (non-fatal — vector search is optional)
    try {
      await initMilvus();
      console.log('Milvus initialized successfully');
    } catch (milvusError) {
      console.warn('⚠️  Milvus unavailable — vector search features will be disabled.');
      console.warn('   To enable, start Milvus at', process.env.MILVUS_ADDRESS || 'localhost:19530');
      console.warn('   Docker: docker run -d --name milvus-standalone -p 19530:19530 -p 9091:9091 milvusdb/milvus:v2.4.0 standalone');
    }

    app.listen(PORT, () => {
      console.log(`Server running on http://localhost:${PORT}`);
    });
  } catch (error) {
    console.error('Unable to connect to the database:', error);
    process.exit(1);
  }
}

startServer();