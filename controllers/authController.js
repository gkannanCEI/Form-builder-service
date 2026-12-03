const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const { GrantsUser } = require('../models');
const { Op } = require('sequelize');

/**
 * Registers a new user in the shared `grants-dpp` database.
 *
 * The `users` table there is shared with another application and has both
 * `password` and `password_hash` columns. We populate both with the same
 * bcrypt hash to remain compatible regardless of which column the other
 * application reads from.
 */
const register = async (req, res) => {
  try {
    const { username, email, password, role } = req.body;

    console.log('Registration attempt:', { username, email, role });

    if (!username || !email || !password) {
      console.log('Missing required fields');
      return res.status(400).json({ message: 'Username, email, and password are required' });
    }

    const existingUser = await GrantsUser.findOne({
      where: {
        [Op.or]: [{ email }, { username }]
      }
    });
    if (existingUser) {
      const field = existingUser.email === email ? 'Email' : 'Username';
      console.log(`${field} already exists:`, existingUser.email === email ? email : username);
      return res.status(400).json({ message: `${field} already exists` });
    }

    const hashedPassword = await bcrypt.hash(password, 10);
    const user = await GrantsUser.create({
      username,
      email,
      password: hashedPassword,
      passwordHash: hashedPassword,
      role: role || 'user',
      active: true,
      createdUser: username,
      updatedUser: username,
      createdDate: new Date(),
      updatedDate: new Date(),
      version: 1,
    });

    console.log('User registered successfully:', user.id);
    res.status(201).json({ message: 'User registered successfully', userId: user.id });
  } catch (error) {
    console.error('Registration error:', error);
    res.status(500).json({ error: error.message });
  }
};

/**
 * Authenticates a user against the shared `grants-dpp` database.
 *
 * Checks `password_hash` first (preferred, since it explicitly signals a
 * bcrypt hash), falling back to `password` if `password_hash` is empty —
 * this keeps compatibility with accounts created by the other application
 * that may only populate one of the two columns.
 */
const login = async (req, res) => {
  try {
    const { email, password } = req.body;

    if (!email || !password) {
      return res.status(400).json({ message: 'Email and password are required' });
    }

    const user = await GrantsUser.findOne({ where: { email } });
    if (!user) return res.status(404).json({ message: 'User not found' });

    if (user.active === false) {
      return res.status(403).json({ message: 'This account has been deactivated' });
    }

    const storedHash = user.passwordHash || user.password;
    if (!storedHash) {
      console.error(`User ${user.id} has no password or password_hash set`);
      return res.status(401).json({ message: 'Invalid credentials' });
    }

    const isMatch = await bcrypt.compare(password, storedHash);
    if (!isMatch) return res.status(401).json({ message: 'Invalid credentials' });

    const token = jwt.sign(
      { id: user.id, role: user.role },
      process.env.JWT_SECRET || 'your_jwt_secret',
      { expiresIn: '1d' }
    );

    res.json({
      token,
      user: {
        id: user.id,
        username: user.username,
        email: user.email,
        role: user.role
      }
    });
  } catch (error) {
    console.error('Login error:', error);
    res.status(500).json({ error: error.message });
  }
};

module.exports = { register, login };
