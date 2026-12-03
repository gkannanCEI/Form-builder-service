const { DataTypes } = require('sequelize');

module.exports = (sequelize) => {
  const KnowledgeBase = sequelize.define('KnowledgeBase', {
    id: {
      type: DataTypes.UUID,
      defaultValue: DataTypes.UUIDV4,
      primaryKey: true,
    },
    key: {
      type: DataTypes.STRING,
      allowNull: false,
    },
    value: {
      type: DataTypes.TEXT,
      allowNull: false,
    },
    // References `grants-dpp`.users.id (BIGINT). Application-level reference
    // only — PostgreSQL cannot enforce foreign keys across separate databases.
    userId: {
      type: DataTypes.BIGINT,
      allowNull: false,
    },
    type: {
      type: DataTypes.ENUM('manual', 'document'),
      defaultValue: 'manual',
      allowNull: false,
    },
    fileName: {
      type: DataTypes.STRING,
      allowNull: true,
    },
    fileSize: {
      type: DataTypes.INTEGER,
      allowNull: true,
    },
  });

  return KnowledgeBase;
};
