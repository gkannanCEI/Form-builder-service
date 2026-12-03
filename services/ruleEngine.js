/**
 * Validation & Rule Engine (Server)
 * Mirrors client/src/services/validationEngine.js — keep in sync.
 */

// ─── Operator Evaluator ───────────────────────────────────────────────────────

const evaluateRule = (rule, data) => {
  const { field, operator, value, value2 } = rule;
  const fieldValue = data[field];

  switch (operator) {
    case 'equals':
      return String(fieldValue ?? '') == String(value ?? '');
    case 'not_equals':
      return String(fieldValue ?? '') != String(value ?? '');
    case 'contains':
      return String(fieldValue || '').toLowerCase().includes(String(value || '').toLowerCase());
    case 'greater_than':
      return Number(fieldValue || 0) > Number(value);
    case 'less_than':
      return Number(fieldValue || 0) < Number(value);
    case 'between': {
      const n = Number(fieldValue);
      return n >= Number(value) && n <= Number(value2);
    }
    case 'not_between': {
      const n = Number(fieldValue);
      return n < Number(value) || n > Number(value2);
    }
    case 'regex':
      try { return new RegExp(value).test(String(fieldValue || '')); }
      catch { return false; }
    case 'is_empty':
      return !fieldValue || String(fieldValue).trim().length === 0;
    case 'is_not_empty':
      return !!fieldValue && String(fieldValue).trim().length > 0;
    default:
      return true;
  }
};

// ─── Resolve "today" shorthand ───────────────────────────────────────────────

const resolveDate = (val) => {
  if (!val) return null;
  if (val === 'today') return new Date().toISOString().split('T')[0];
  return val;
};

// ─── Field-Level Validation ───────────────────────────────────────────────────


const getOptionsArray = (options) => {
  if (!options) return [];
  if (Array.isArray(options)) return options.map(o => String(o).trim());
  if (typeof options === 'string') {
    return options.split('\n').map(o => o.trim()).filter(Boolean);
  }
  return [];
};

const validateField = (field, value, formData = {}) => {
  const v = field.validation || {};
  const type = field.type;

  // 0b. Field Conditional "Show When" Visibility check
  if (!isFieldVisible(field, formData)) {
    return null; // Bypasses validation completely when field is hidden!
  }
  // 1. Required check depending on type
  let isValueEmpty = !value || String(value).trim() === '';
  let parsedEmailConfirm = null;
  let parsedPasswordConfirm = null;
  let parsedRange = null;
  let parsedFiles = [];
  let selections = [];

  // Parse arrays/selections for list types
  if (['checkbox_group', 'multiselect', 'select', 'radio', 'checkbox'].includes(type)) {
    if (Array.isArray(value)) {
      selections = value;
    } else if (typeof value === 'string' && value.trim()) {
      if (value.startsWith('[')) {
        try { selections = JSON.parse(value); } catch { selections = value.split(',').map(s => s.trim()); }
      } else {
        selections = value.split(',').map(s => s.trim());
      }
    }
    isValueEmpty = selections.length === 0;
  } else if (type === 'email_confirm') {
    try {
      parsedEmailConfirm = typeof value === 'object' ? value : JSON.parse(value || '{}');
    } catch {
      parsedEmailConfirm = { email: value || '', confirmEmail: '' };
    }
    isValueEmpty = !parsedEmailConfirm.email || String(parsedEmailConfirm.email).trim() === '';
  } else if (type === 'password_confirm') {
    try {
      parsedPasswordConfirm = typeof value === 'object' ? value : JSON.parse(value || '{}');
    } catch {
      parsedPasswordConfirm = { password: value || '', confirmPassword: '' };
    }
    isValueEmpty = !parsedPasswordConfirm.password || String(parsedPasswordConfirm.password).trim() === '';
  } else if (type === 'checkbox_single') {
    // Single checkbox is empty if it's not checked (falsy)
    isValueEmpty = !(value === true || value === 'true' || value === 'on');
  } else if (type === 'radio_yes_no') {
    isValueEmpty = value !== 'Yes' && value !== 'No';
  } else if (type === 'dropdown') {
    // Dropdown is empty if selected value is blank, null, or equals default placeholder
    const placeholder = v.placeholder || 'Select...';
    isValueEmpty = !value || String(value).trim() === '' || String(value).trim() === placeholder;
  } else if (type === 'date_range') {
    try {
      parsedRange = typeof value === 'object' ? value : JSON.parse(value || '{}');
    } catch {
      parsedRange = {};
    }
    const startVal = parsedRange ? parsedRange.startDate : '';
    const endVal = parsedRange ? parsedRange.endDate : '';
    const startRequired = field.required || v.startRequired;
    const endRequired = field.required || v.endRequired;
    
    if (startRequired && endRequired) {
      isValueEmpty = !startVal || !endVal;
    } else if (startRequired) {
      isValueEmpty = !startVal;
    } else if (endRequired) {
      isValueEmpty = !endVal;
    } else {
      isValueEmpty = !startVal && !endVal;
    }
  } else if (['file_upload', 'multiple_file_upload', 'image_upload', 'drag_drop_upload', 'doc_preview'].includes(type)) {
    if (value) {
      if (typeof value === 'object') {
        if (Array.isArray(value)) {
          parsedFiles = value;
        } else if (typeof FileList !== 'undefined' && value instanceof FileList) {
          parsedFiles = Array.from(value);
        } else if (value.name || value.size) {
          parsedFiles = [value];
        } else if (value.files && Array.isArray(value.files)) {
          parsedFiles = value.files;
        } else {
          parsedFiles = [value];
        }
      } else if (typeof value === 'string' && value.trim()) {
        if (value.startsWith('[') || value.startsWith('{')) {
          try {
            const parsed = JSON.parse(value);
            parsedFiles = Array.isArray(parsed) ? parsed : [parsed];
          } catch (e) {
            parsedFiles = [{ name: value }];
          }
        } else {
          parsedFiles = [{ name: value }];
        }
      }
    }
    
    if (type === 'doc_preview') {
      const targetFieldId = v.targetFileField;
      if (targetFieldId && formData[targetFieldId]) {
        const targetVal = formData[targetFieldId];
        let targetFiles = [];
        if (typeof targetVal === 'object') {
          if (Array.isArray(targetVal)) targetFiles = targetVal;
          else if (typeof FileList !== 'undefined' && targetVal instanceof FileList) targetFiles = Array.from(targetVal);
          else if (targetVal.name || targetVal.size) targetFiles = [targetVal];
        } else if (typeof targetVal === 'string' && targetVal.trim()) {
          if (targetVal.startsWith('[') || targetVal.startsWith('{')) {
            try {
              const parsed = JSON.parse(targetVal);
              targetFiles = Array.isArray(parsed) ? parsed : [parsed];
            } catch (e) {
              targetFiles = [{ name: targetVal }];
            }
          } else {
            targetFiles = [{ name: targetVal }];
          }
        }
        if (targetFiles.length > 0) {
          parsedFiles = targetFiles;
        }
      }
    }
    
    isValueEmpty = parsedFiles.length === 0;
  }
  if (field.required && isValueEmpty) {
    return `${field.label || 'This field'} is required`;
  }

  // 2. Mandatory single checkbox check
  if (type === 'checkbox_single' && v.mandatoryChecked) {
    const isChecked = value === true || value === 'true' || value === 'on';
    if (!isChecked) {
      return v.message || 'You must check/agree to this field to proceed';
    }
  }

  if (isValueEmpty) return null; // If not required and empty, no further validation needed

  // 3. Specific field type validations
  const strVal = typeof value === 'object' ? '' : String(value).trim();

  // ─── Text-like types (min / max length) ───
  if (['text', 'textarea', 'email', 'password', 'phone', 'url'].includes(type)) {
    const len = strVal.length;
    if (v.minLength !== undefined && len < Number(v.minLength)) {
      return `Minimum ${v.minLength} characters required`;
    }
    if (v.maxLength !== undefined && len > Number(v.maxLength)) {
      return `Maximum ${v.maxLength} characters allowed`;
    }
  }

  // ─── Whole Number ───
  if (type === 'whole_number') {
    const num = Number(value);
    if (isNaN(num)) return 'Must be a valid number';
    if (num % 1 !== 0) return 'Must be a whole number (no decimals)';
    if (v.min !== undefined && num < Number(v.min)) return `Minimum value is ${v.min}`;
    if (v.max !== undefined && num > Number(v.max)) return `Maximum value is ${v.max}`;
  }

  // ─── Decimal Number ───
  if (type === 'decimal_number') {
    const num = Number(value);
    if (isNaN(num)) return 'Must be a valid number';
    if (v.min !== undefined && num < Number(v.min)) return `Minimum value is ${v.min}`;
    if (v.max !== undefined && num > Number(v.max)) return `Maximum value is ${v.max}`;
    if (v.decimalPlaces !== undefined) {
      const parts = strVal.split('.');
      if (parts.length > 1 && parts[1].length > Number(v.decimalPlaces)) {
        return `Maximum ${v.decimalPlaces} decimal places allowed`;
      }
    }
  }

  // ─── Currency Input ───
  if (type === 'currency') {
    const num = Number(value);
    if (isNaN(num)) return 'Must be a valid currency amount';
    if (v.min !== undefined && num < Number(v.min)) return `Minimum amount is $${Number(v.min).toFixed(2)}`;
    if (v.max !== undefined && num > Number(v.max)) return `Maximum amount is $${Number(v.max).toFixed(2)}`;
    
    const decPlaces = v.decimalPlaces !== undefined ? Number(v.decimalPlaces) : 2; // Default to 2 decimals
    const parts = strVal.split('.');
    if (parts.length > 1 && parts[1].length > decPlaces) {
      return `Maximum ${decPlaces} decimal places allowed`;
    }
  }

  // ─── Percentage Input ───
  if (type === 'percentage') {
    const num = Number(value);
    if (isNaN(num)) return 'Must be a valid percentage';
    if (v.min !== undefined && num < Number(v.min)) return `Minimum percentage is ${v.min}%`;
    if (v.max !== undefined && num > Number(v.max)) return `Maximum percentage is ${v.max}%`;
  }

  // ─── Email ───
  if (type === 'email') {
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(strVal)) {
      return 'Enter a valid email address';
    }
  }

  // ─── Email & Confirm Email Combination ───
  if (type === 'email_confirm') {
    const email = String(parsedEmailConfirm.email).trim();
    const confirmEmail = String(parsedEmailConfirm.confirmEmail).trim();
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
      return 'Enter a valid primary email address';
    }
    if (v.maxLength !== undefined && email.length > Number(v.maxLength)) {
      return `Primary email exceeds maximum ${v.maxLength} characters`;
    }
    if (!confirmEmail) {
      return 'Confirm email is required';
    }
    if (email !== confirmEmail) {
      return 'Confirm email does not match primary email';
    }
  }

  // ─── Password & Confirm Password Combination ───
  if (type === 'password_confirm') {
    const password = parsedPasswordConfirm.password;
    const confirmPassword = parsedPasswordConfirm.confirmPassword;
    if (v.minLength !== undefined && password.length < Number(v.minLength)) {
      return `Password must be at least ${v.minLength} characters`;
    }
    if (v.maxLength !== undefined && password.length > Number(v.maxLength)) {
      return `Password maximum length is ${v.maxLength} characters`;
    }
    if (!confirmPassword) {
      return 'Confirm password is required';
    }
    if (password !== confirmPassword) {
      return 'Confirm password does not match primary password';
    }
  }

  // ─── Phone Number ───
  if (type === 'phone') {
    if (!/^\+?[\d\s\-()]{7,20}$/.test(strVal)) {
      return 'Enter a valid phone number (digits, spaces, hyphens, and parentheses only)';
    }
  }

  // ─── URL / Web Address ───
  if (type === 'url') {
    const urlRegex = /^(https?:\/\/)?(www\.)?[-a-zA-Z0-9@:%._\+~#=]{1,256}\.[a-zA-Z0-9()]{1,6}\b([-a-zA-Z0-9()@:%_\+.~#?&//=\s]*)$/;
    if (!urlRegex.test(strVal)) {
      return 'Enter a valid web address';
    }
  }

  // ─── Date Picker ───
  if (type === 'date') {
    const inputDate = new Date(value);
    if (isNaN(inputDate)) return 'Invalid date';
    const minDate = resolveDate(v.minDate);
    const maxDate = resolveDate(v.maxDate);
    if (minDate && new Date(value) < new Date(minDate))
      return `Date must be on or after ${minDate}`;
    if (maxDate && new Date(value) > new Date(maxDate))
      return `Date must be on or before ${maxDate}`;
  }

  // ─── Date Range Picker ───
  if (type === 'date_range') {
    let parsedRange = null;
    try {
      parsedRange = typeof value === 'object' ? value : JSON.parse(value || '{}');
    } catch {
      parsedRange = {};
    }
    const startVal = parsedRange ? parsedRange.startDate : '';
    const endVal = parsedRange ? parsedRange.endDate : '';
    const startRequired = field.required || v.startRequired;
    const endRequired = field.required || v.endRequired;
    
    if (startRequired && (!startVal || String(startVal).trim() === '')) {
      return 'Start date is required';
    }
    if (endRequired && (!endVal || String(endVal).trim() === '')) {
      return 'End date is required';
    }
    if (startVal && !endVal && endRequired) {
      return 'End date is required when start date is entered';
    }
    if (endVal && !startVal && startRequired) {
      return 'Start date is required when end date is entered';
    }
    if (startVal && endVal) {
      const startD = new Date(startVal);
      const endD = new Date(endVal);
      if (isNaN(startD)) return 'Invalid start date';
      if (isNaN(endD)) return 'Invalid end date';
      if (endD < startD) {
        return 'End date should be greater than or equal to start date';
      }
    }
  }

  // ─── Time Picker ───
  if (type === 'time') {
    if (v.minTime && value < v.minTime) {
      return `Time must be at or after ${v.minTime}`;
    }
    if (v.maxTime && value > v.maxTime) {
      return `Time must be at or before ${v.maxTime}`;
    }
  }

  // ─── Date-Time Picker ───
  if (type === 'datetime') {
    const inputDt = new Date(value);
    if (isNaN(inputDt)) return 'Invalid date-time format';
    if (v.minDateTime) {
      const minDt = new Date(v.minDateTime);
      if (!isNaN(minDt) && inputDt < minDt) {
        return `Date-time must be on or after ${v.minDateTime.replace('T', ' ')}`;
      }
    }
    if (v.maxDateTime) {
      const maxDt = new Date(v.maxDateTime);
      if (!isNaN(maxDt) && inputDt > maxDt) {
        return `Date-time must be on or before ${v.maxDateTime.replace('T', ' ')}`;
      }
    }
  }

  // ─── Month Picker ───
  if (type === 'month') {
    const monthRegex = /^\d{4}-\d{2}$/;
    if (!monthRegex.test(strVal)) {
      return 'Enter a valid month in YYYY-MM format';
    }
    if (v.minMonth && strVal < v.minMonth) {
      return `Month must be on or after ${v.minMonth}`;
    }
    if (v.maxMonth && strVal > v.maxMonth) {
      return `Month must be on or before ${v.maxMonth}`;
    }
  }

  // ─── Year Picker ───
  if (type === 'year') {
    const strVal = String(value).trim();
    const yearRegex = /^\d{4}$/;
    if (!yearRegex.test(strVal)) {
      return 'Year must be exactly 4 digits (e.g., 2024)';
    }
    const yrNum = Number(strVal);
    if (v.minYear !== undefined && yrNum < Number(v.minYear)) {
      return `Year must be on or after ${v.minYear}`;
    }
    if (v.maxYear !== undefined && yrNum > Number(v.maxYear)) {
      return `Year must be on or before ${v.maxYear}`;
    }
  }

  // ─── Single Option validations (radio_group, dropdown, select, radio) ───
  if (['radio_group', 'dropdown', 'select', 'radio'].includes(type)) {
    const optsArray = getOptionsArray(field.options);
    if (optsArray.length > 0 && !optsArray.includes(strVal)) {
      return `Selected option is invalid or not in configured list`;
    }
  }

  // ─── Multi Selection Group validations (checkbox_group, multiselect, checkbox) ───
  if (['checkbox_group', 'multiselect', 'checkbox'].includes(type)) {
    if (v.minSelections !== undefined && selections.length < Number(v.minSelections)) {
      return v.message || `Select at least ${v.minSelections} option${v.minSelections !== 1 ? 's' : ''}`;
    }
    if (v.maxSelections !== undefined && selections.length > Number(v.maxSelections)) {
      return v.message || `Select no more than ${v.maxSelections} option${v.maxSelections !== 1 ? 's' : ''}`;
    }
    // Verify each selected value matches option list
    const optsArray = getOptionsArray(field.options);
    if (optsArray.length > 0) {
      const invalidSel = selections.find(sel => !optsArray.includes(sel));
      if (invalidSel) {
        return `Selected option "${invalidSel}" is invalid`;
      }
    }
  }

  // Custom regex
  // ─── File & Media validations (file_upload, multiple_file_upload, image_upload, drag_drop_upload, doc_preview) ───
  if (['file_upload', 'multiple_file_upload', 'image_upload', 'drag_drop_upload', 'doc_preview'].includes(type)) {
    const validateFileConstraints = (file, allowedTypesStr, maxSizeMB) => {
      if (!file) return null;
      const name = file.name || '';
      const size = file.size || 0;
      const mimeType = file.type || '';

      if (maxSizeMB && size > Number(maxSizeMB) * 1024 * 1024) {
        return `File "${name}" exceeds the maximum allowed size of ${maxSizeMB} MB`;
      }

      if (allowedTypesStr && allowedTypesStr.trim()) {
        const allowed = allowedTypesStr.split(',').map(t => t.trim().toLowerCase());
        const ext = '.' + name.split('.').pop().toLowerCase();
        
        const isAllowed = allowed.some(pattern => {
          if (pattern === '*' || pattern === '*/*') return true;
          if (pattern.startsWith('.')) {
            return ext === pattern;
          }
          if (pattern.endsWith('/*')) {
            const mainType = pattern.split('/')[0];
            return mimeType.startsWith(mainType + '/');
          }
          return mimeType === pattern || ext === '.' + pattern;
        });

        if (!isAllowed) {
          return `File "${name}" is of an unsupported type. Allowed types: ${allowedTypesStr}`;
        }
      }
      return null;
    };

    if (type === 'file_upload') {
      const fileError = validateFileConstraints(parsedFiles[0], v.allowedTypes, v.maxFileSize);
      if (fileError) return fileError;
    }

    if (type === 'multiple_file_upload') {
      if (v.minFiles !== undefined && parsedFiles.length < Number(v.minFiles)) {
        return `Please upload at least ${v.minFiles} file(s)`;
      }
      if (v.maxFiles !== undefined && parsedFiles.length > Number(v.maxFiles)) {
        return `You can upload a maximum of ${v.maxFiles} file(s)`;
      }
      for (const file of parsedFiles) {
        const fileError = validateFileConstraints(file, v.allowedTypes, v.maxFileSize);
        if (fileError) return fileError;
      }
    }

    if (type === 'image_upload') {
      const allowedImgTypes = v.allowedTypes || '.png,.jpg,.jpeg,.gif,.webp';
      for (const file of parsedFiles) {
        const fileError = validateFileConstraints(file, allowedImgTypes, v.maxFileSize);
        if (fileError) return fileError;
      }
    }

    if (type === 'drag_drop_upload') {
      if (v.maxFiles !== undefined && parsedFiles.length > Number(v.maxFiles)) {
        return `You can upload a maximum of ${v.maxFiles} file(s)`;
      }
      for (const file of parsedFiles) {
        const fileError = validateFileConstraints(file, v.allowedTypes, v.maxFileSize);
        if (fileError) return fileError;
      }
    }

    if (type === 'doc_preview') {
      const supportedPreviewTypes = v.supportedPreviewTypes || '.pdf,.png,.jpg,.jpeg,.gif,.txt';
      const fileToPreview = parsedFiles[0];
      if (fileToPreview) {
        const name = fileToPreview.name || '';
        const mimeType = fileToPreview.type || '';
        const ext = '.' + name.split('.').pop().toLowerCase();
        
        const allowed = supportedPreviewTypes.split(',').map(t => t.trim().toLowerCase());
        const isSupported = allowed.some(pattern => {
          if (pattern === '*' || pattern === '*/*') return true;
          if (pattern.startsWith('.')) return ext === pattern;
          return mimeType === pattern || ext === '.' + pattern;
        });

        if (!isSupported) {
          return v.previewUnavailableMessage || `Preview unavailable for file "${name}". Supported preview types: ${supportedPreviewTypes}`;
        }
      } else {
        return 'Please upload a document to preview';
      }
    }
  }

  
  if (v.regex) {
    try {
      if (!new RegExp(v.regex).test(strVal))
        return v.message || 'Invalid format';
    } catch {
      return 'Invalid regex pattern configured';
    }
  }

  return null;
};

// ─── Process-Level (Submission Gatekeeper) ───────────────────────────────────

const evaluateProcessRules = (form, submissionData, overrides = []) => {
  const results = [];
  const rules = form.validationRules || [];

  for (const rule of rules) {
    const isMet = evaluateRule(rule, submissionData);

    if (!isMet) {
      // Overrides only satisfy 'warning' severity — 'error' is a hard block
      const hasOverride =
        rule.severity === 'warning' &&
        overrides.some(
          o => o.ruleId === rule.id &&
          form.overrideCodes?.some(c => c.code === o.code && c.ruleId === rule.id)
        );

      if (!hasOverride) {
        results.push({
          ruleId: rule.id,
          message: rule.message || 'Validation rule failed',
          severity: rule.severity || 'error',
        });
      }
    }
  }

  return results;
};

// ─── Server-side field validation using structure.sections (source of truth) ──

const validateAllFields = (form, data) => {
  const fieldErrors = {};

  // Prefer structure.sections (JSONB source of truth) over relational model
  const sections =
    form.structure?.sections?.length
      ? form.structure.sections
      : (form.Sections || []).map(s => ({
          ...s.toJSON?.() ?? s,
          fields: (s.Fields || []).map(f => f.toJSON?.() ?? f),
        }));

  for (const section of sections) {
    const fields = section.fields || section.Fields || [];
    for (const field of fields) {
      const fieldId = field.id || field.label;
      const error = validateField(field, data[fieldId], data);
      if (error) fieldErrors[fieldId] = error;
    }
  }

  return fieldErrors;
};

const evaluateRuleGroup = (rules, logic = 'AND', data) => {
  if (!rules || rules.length === 0) return true;
  if (logic === 'OR') return rules.some(r => evaluateRule(r, data));
  return rules.every(r => evaluateRule(r, data));
};

const isFieldVisible = (field, formData) => {
  const rules = field.visibilityRules || [];
  if (rules.length === 0) return true;
  const logic = field.visibilityLogic || 'AND';
  return evaluateRuleGroup(rules, logic, formData);
};

module.exports = {
  evaluateRule,
  evaluateProcessRules,
  validateField,
  validateAllFields,
  isFieldVisible,
  evaluateRuleGroup,
};
