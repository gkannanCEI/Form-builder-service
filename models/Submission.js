const { DataTypes } = require('sequelize');

module.exports = (sequelize) => {
  const Submission = sequelize.define('Submission', {
    id: {
      type: DataTypes.UUID,
      defaultValue: DataTypes.UUIDV4,
      primaryKey: true,
    },
    data: {
      type: DataTypes.JSONB,
      allowNull: false,
    },
    // References `grants-dpp`.users.id (BIGINT). Application-level reference
    // only — this model lives in forms_db while users lives in grants-dpp,
    // and PostgreSQL cannot enforce foreign keys across separate databases.
    userId: {
      type: DataTypes.BIGINT,
      allowNull: true,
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
  return Submission;
};