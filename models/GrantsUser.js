const { DataTypes } = require('sequelize');

/**
 * Maps to the pre-existing `users` table in the `grants-dpp` database.
 * This table is shared with another application, so its schema is treated
 * as fixed/external — Sequelize sync will NOT alter this table.
 */
module.exports = (sequelize) => {
  const GrantsUser = sequelize.define(
    'GrantsUser',
    {
      id: {
        type: DataTypes.BIGINT,
        autoIncrement: true,
        primaryKey: true,
      },
      username: {
        type: DataTypes.STRING(50),
        allowNull: false,
        unique: true,
      },
      email: {
        type: DataTypes.STRING(100),
        allowNull: false,
        unique: true,
        validate: {
          isEmail: true,
        },
      },
      password: {
        type: DataTypes.STRING(255),
        allowNull: true,
      },
      passwordHash: {
        type: DataTypes.STRING(255),
        allowNull: true,
        field: 'password_hash',
      },
      role: {
        type: DataTypes.STRING(50),
        defaultValue: 'user',
      },
      active: {
        type: DataTypes.BOOLEAN,
        defaultValue: true,
      },
      createdUser: {
        type: DataTypes.STRING(255),
        allowNull: true,
        field: 'created_user',
      },
      updatedUser: {
        type: DataTypes.STRING(255),
        allowNull: true,
        field: 'updated_user',
      },
      createdDate: {
        type: DataTypes.DATE,
        allowNull: true,
        field: 'created_date',
      },
      updatedDate: {
        type: DataTypes.DATE,
        allowNull: true,
        field: 'updated_date',
      },
      version: {
        type: DataTypes.BIGINT,
        allowNull: true,
      },
    },
    {
      tableName: 'users',
      timestamps: true,
      createdAt: 'created_at',
      updatedAt: 'updated_at',
      // This table already exists and is owned by another application.
      // Never let sequelize.sync() attempt to modify its structure.
      freezeTableName: true,
    }
  );
  return GrantsUser;
};
