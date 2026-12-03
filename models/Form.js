const { DataTypes } = require('sequelize');

module.exports = (sequelize) => {
  const Form = sequelize.define('Form', {
    id: {
      type: DataTypes.UUID,
      defaultValue: DataTypes.UUIDV4,
      primaryKey: true,
    },
    title: {
      type: DataTypes.STRING,
      allowNull: false,
    },
    description: {
      type: DataTypes.TEXT,
    },
    structure: {
      type: DataTypes.JSONB,
      defaultValue: { sections: [] },
    },
    status: {
      type: DataTypes.ENUM('draft', 'published'),
      defaultValue: 'draft',
    },
    validationRules: {
      type: DataTypes.JSONB,
      defaultValue: [],
    },
    overrideCodes: {
      type: DataTypes.JSONB,
      defaultValue: [], // [{ code: 'MANAGER123', ruleId: 'rule1' }]
    },
    fundingRoundId: {
      type: DataTypes.STRING,
      allowNull: true,
    },
    screenBuilderStatus: {
      type: DataTypes.STRING(30),
      allowNull: false,
      defaultValue: 'DISABLED',
    },
    // References `grants-dpp`.users.id (BIGINT). This is an application-level
    // reference only — PostgreSQL cannot enforce a real foreign key across
    // separate databases, and this table now lives in the `grants-dpp` DB
    // alongside that users table (same DB, but owned/synced by this app).
    creatorId: {
      type: DataTypes.BIGINT,
      allowNull: true,
    },
  });
  return Form;
};