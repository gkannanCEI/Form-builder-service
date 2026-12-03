const { DataTypes } = require('sequelize');

module.exports = (sequelize) => {
  const AccessCode = sequelize.define('AccessCode', {
    id: {
      type: DataTypes.UUID,
      defaultValue: DataTypes.UUIDV4,
      primaryKey: true,
    },
    code: {
      type: DataTypes.STRING,
      allowNull: false,
      unique: true,
    },
    expiresAt: {
      type: DataTypes.DATE,
    },
    used: {
      type: DataTypes.BOOLEAN,
      defaultValue: false,
    },
    // References `grants-dpp`.Forms.id (UUID). Application-level reference
    // only — this model lives in forms_db while Form now lives in
    // grants-dpp, and PostgreSQL cannot enforce foreign keys across
    // separate databases. Resolved via manual lookups in controllers.
    formId: {
      type: DataTypes.UUID,
      allowNull: false,
    },
  });
  return AccessCode;
};
