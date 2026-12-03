const { DataTypes } = require('sequelize');

module.exports = (sequelize) => {
  const Field = sequelize.define('Field', {
    id: {
      type: DataTypes.UUID,
      defaultValue: DataTypes.UUIDV4,
      primaryKey: true,
    },
    label: {
      type: DataTypes.STRING,
      allowNull: false,
    },
    type: {
      type: DataTypes.STRING,
      allowNull: false,
    },
    required: {
      type: DataTypes.BOOLEAN,
      defaultValue: false,
    },
    options: {
      type: DataTypes.JSONB,
      defaultValue: {},
    },
    order: {
      type: DataTypes.INTEGER,
      defaultValue: 0,
    },
    validation: {
      type: DataTypes.JSONB,
      defaultValue: {}, // { regex: '...', message: '...', min: 0, max: 100 }
    },
    isSupplement: {
      type: DataTypes.BOOLEAN,
      defaultValue: false,
    },
  });
  return Field;
};
