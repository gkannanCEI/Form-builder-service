/**
 * LangChain tool definitions for form building actions and knowledge base search.
 * These are bound to the Gemini model via bindTools() so the model
 * calls them natively through function-calling — no JSON prompt engineering needed.
 *
 * Each tool call is collected and returned to the client as an `actions` array
 * that FormBuilder already knows how to apply.
 */

const { tool } = require('@langchain/core/tools');
const { z } = require('zod');
const { searchMilvus } = require('./milvus');
const { FIELD_TYPES: FIELD_TYPE_VALUES } = require('./formGenerationService');

// Single source of truth for allowed field types lives in formGenerationService.js —
// reused here (wrapped as a zod enum) so the tool-calling schema and the
// structured-generation schema can never drift out of sync.
const FIELD_TYPES = z.enum(FIELD_TYPE_VALUES);

// ── add_field ────────────────────────────────────────────────────────────────
const addFieldTool = tool(
  async (input) => {
    // The executor collects tool calls; the function just echoes back for the model.
    return `Added field "${input.label}" (${input.fieldType}) to section ${input.sectionIndex}.`;
  },
  {
    name: 'add_field',
    description: 'Add a new field to a form section. Use this whenever the user asks to add a field, question, or input.',
    schema: z.object({
      label:        z.string().describe('The display label for the field, e.g. "Full Name"'),
      fieldType:    FIELD_TYPES.describe('The type of input field'),
      required:     z.boolean().default(false).describe('Whether the field is required'),
      sectionIndex: z.number().int().min(0).default(0).describe('Zero-based index of the target section'),
      options:      z.array(z.string()).default([]).describe('Options list for select/radio/checkbox fields'),
      isSupplement: z.boolean().default(false).describe('Whether the field is a supplemental/supplementary question. Set to true if the user requests it to be under a supplement/supplementary section or part, or asks to mark it as a supplement question.'),
    }),
  }
);

// ── add_section ───────────────────────────────────────────────────────────────
const addSectionTool = tool(
  async (input) => `Added section "${input.title}".`,
  {
    name: 'add_section',
    description: 'Add a new section (group of fields) to the form.',
    schema: z.object({
      title: z.string().describe('Title of the new section'),
    }),
  }
);

// ── update_field_options ──────────────────────────────────────────────────────
const updateFieldOptionsTool = tool(
  async (input) => `Updated options for field "${input.fieldId}".`,
  {
    name: 'update_field_options',
    description: 'Set or replace the options list for a select, radio, or checkbox field. Use the exact field label as fieldId.',
    schema: z.object({
      fieldId: z.string().describe('Exact label of the field to update, e.g. "Country"'),
      options: z.array(z.string()).describe('New options list'),
    }),
  }
);

// ── update_field ──────────────────────────────────────────────────────────────
const updateFieldTool = tool(
  async (input) => `Updated field "${input.fieldId}".`,
  {
    name: 'update_field',
    description: 'Update properties of an existing field (label, type, required, options, or a pre-filled value). Use the exact field label as fieldId.',
    schema: z.object({
      fieldId:      z.string().describe('Exact current label of the field to update'),
      sectionIndex: z.number().int().min(0).optional().describe('Section index where the field lives'),
      label:        z.string().optional().describe('New label for the field'),
      fieldType:    FIELD_TYPES.optional().describe('New field type'),
      required:     z.boolean().optional().describe('New required flag'),
      options:      z.array(z.string()).optional().describe('New options list'),
      value:        z.string().optional().describe('Pre-filled default value (used when filling from a document)'),
      isSupplement: z.boolean().optional().describe('Whether the field is a supplemental/supplementary question. Set to true if the user asks to categorize or mark it as a supplement/supplementary question/field, or false to move it to standard fields.'),
    }),
  }
);

// ── update_section_title ──────────────────────────────────────────────────────
const updateSectionTitleTool = tool(
  async (input) => `Renamed section ${input.sectionIndex} to "${input.title}".`,
  {
    name: 'update_section_title',
    description: 'Rename an existing section.',
    schema: z.object({
      sectionIndex: z.number().int().min(0).describe('Zero-based index of the section to rename'),
      title:        z.string().describe('New section title'),
    }),
  }
);

// ── update_title ──────────────────────────────────────────────────────────────
const updateTitleTool = tool(
  async (input) => `Updated form title to "${input.title}".`,
  {
    name: 'update_title',
    description: 'Update the overall form title.',
    schema: z.object({
      title: z.string().describe('New form title'),
    }),
  }
);

// ── update_description ────────────────────────────────────────────────────────
const updateDescriptionTool = tool(
  async (input) => `Updated form description.`,
  {
    name: 'update_description',
    description: 'Update the overall form description.',
    schema: z.object({
      description: z.string().describe('New form description'),
    }),
  }
);

// ── set_field_validation ──────────────────────────────────────────────────────
const setFieldValidationTool = tool(
  async (input) => `Set validation on field "${input.fieldId}".`,
  {
    name: 'set_field_validation',
    description: 'Set or update field-level validation constraints on an existing field (min/max length, numeric range, date range, regex pattern). Use the exact field label as fieldId.',
    schema: z.object({
      fieldId:      z.string().describe('Exact label of the field to update, e.g. "Email"'),
      sectionIndex: z.number().int().min(0).optional().describe('Section index where the field lives'),
      minLength:    z.number().int().min(0).optional().describe('Minimum character length (text fields)'),
      maxLength:    z.number().int().min(0).optional().describe('Maximum character length (text fields)'),
      min:          z.number().optional().describe('Minimum numeric value (number fields)'),
      max:          z.number().optional().describe('Maximum numeric value (number fields)'),
      minDate:      z.string().optional().describe('Earliest allowed date as YYYY-MM-DD, or "today"'),
      maxDate:      z.string().optional().describe('Latest allowed date as YYYY-MM-DD, or "today"'),
      minTime:      z.string().optional().describe('Earliest allowed time as HH:MM'),
      maxTime:      z.string().optional().describe('Latest allowed time as HH:MM'),
      minDateTime:  z.string().optional().describe('Earliest allowed date-time as YYYY-MM-DDTHH:MM'),
      maxDateTime:  z.string().optional().describe('Latest allowed date-time as YYYY-MM-DDTHH:MM'),
      minMonth:     z.string().optional().describe('Earliest allowed month as YYYY-MM'),
      maxMonth:     z.string().optional().describe('Latest allowed month as YYYY-MM'),
      minYear:      z.number().optional().describe('Earliest allowed year (4 digits)'),
      maxYear:      z.number().optional().describe('Latest allowed year (4 digits)'),
      startRequired:z.boolean().optional().describe('Whether the start date in a range is required'),
      endRequired:  z.boolean().optional().describe('Whether the end date in a range is required'),
      regex:        z.string().optional().describe('Regex pattern the value must match'),
      message:      z.string().optional().describe('Custom error message shown when validation fails'),
    }),
  }
);

// ── add_process_rule ──────────────────────────────────────────────────────────
const addProcessRuleTool = tool(
  async (input) => `Added process-level rule on field "${input.field}".`,
  {
    name: 'add_process_rule',
    description: 'Add a process-level (submission-gating) validation rule. These run at final submission. Use "error" severity to hard-block, "warning" to allow override with a manager code.',
    schema: z.object({
      field:    z.string().describe('Exact field label the rule evaluates'),
      operator: z.enum(['equals','not_equals','contains','greater_than','less_than','between','not_between','regex','is_empty','is_not_empty']).describe('Comparison operator'),
      value:    z.string().default('').describe('Value to compare against (leave empty for is_empty/is_not_empty)'),
      value2:   z.string().optional().describe('Upper bound for between/not_between operators'),
      message:  z.string().describe('Error message shown to the user when this rule fails'),
      severity: z.enum(['error','warning']).default('error').describe('"error" hard-blocks submission; "warning" can be overridden with a manager code'),
    }),
  }
);

// ── add_page_rule ─────────────────────────────────────────────────────────────
const addPageRuleTool = tool(
  async (input) => `Added page-level rule to section ${input.sectionIndex}.`,
  {
    name: 'add_page_rule',
    description: 'Add a page-level (cross-field) validation rule to a section. These are enforced before the user can advance to the next section.',
    schema: z.object({
      sectionIndex: z.number().int().min(0).default(0).describe('Zero-based index of the section to add the rule to'),
      conditions: z.array(z.object({
        field:    z.string().describe('Exact field label'),
        operator: z.enum(['equals','not_equals','contains','greater_than','less_than','between','not_between','regex','is_empty','is_not_empty']),
        value:    z.string().default(''),
        value2:   z.string().optional(),
      })).min(1).describe('One or more conditions for this rule'),
      logic:   z.enum(['AND','OR']).default('AND').describe('Whether ALL (AND) or ANY (OR) conditions must pass'),
      message: z.string().describe('Error message shown when the rule fails'),
    }),
  }
);

// ── remove_field ─────────────────────────────────────────────────────────────
const removeFieldTool = tool(
  async (input) => `Removed field "${input.fieldId}" from section ${input.sectionIndex ?? 'any'}.`,
  {
    name: 'remove_field',
    description: 'Remove an existing field from a section. Use the exact field label as fieldId.',
    schema: z.object({
      fieldId:      z.string().describe('Exact label of the field to remove, e.g. "Full Name"'),
      sectionIndex: z.number().int().min(0).optional().describe('Section index where the field lives — omit to search all sections'),
    }),
  }
);

// ── remove_section ────────────────────────────────────────────────────────────
const removeSectionTool = tool(
  async (input) => `Removed section ${input.sectionIndex}.`,
  {
    name: 'remove_section',
    description: 'Remove an entire section and all its fields from the form. Cannot remove the last remaining section.',
    schema: z.object({
      sectionIndex: z.number().int().min(0).describe('Zero-based index of the section to remove'),
    }),
  }
);

// ── add_override_code ─────────────────────────────────────────────────────────
const addOverrideCodeTool = tool(
  async (input) => `Added override code for rule "${input.ruleId}".`,
  {
    name: 'add_override_code',
    description: 'Add a manager override code that satisfies a specific warning-severity process rule.',
    schema: z.object({
      ruleId: z.string().describe('The id of the warning-severity process rule this code overrides'),
      code:   z.string().describe('The override code string, e.g. "MGR-2024"'),
    }),
  }
);

// ── search_knowledge_base ─────────────────────────────────────────────────────
const searchKnowledgeBaseTool = tool(
  async (input, config) => {
    try {
      const userId = config?.configurable?.userId;
      if (!userId) {
        return 'Error: User ID not provided for knowledge base search.';
      }
      
      const results = await searchMilvus(input.query, userId, input.limit || 5);
      
      if (results.length === 0) {
        return `No relevant information found in knowledge base for query: "${input.query}"`;
      }
      
      const formattedResults = results.map((r, i) => 
        `Result ${i + 1}: ${r.content}`
      ).join('\n\n');
      
      return `Found ${results.length} relevant item(s) in knowledge base:\n\n${formattedResults}`;
    } catch (error) {
      console.error('Knowledge base search error:', error);
      return `Error searching knowledge base: ${error.message}`;
    }
  },
  {
    name: 'search_knowledge_base',
    description: 'Search the user\'s knowledge base for information to help fill form fields. Use this when you need specific information about the user (name, email, address, company details, etc.) that might be stored in their knowledge base. Call this tool with relevant search queries for each field you need to fill.',
    schema: z.object({
      query: z.string().describe('The search query - be specific about what information you need (e.g., "user full name", "email address", "company name", "phone number")'),
      limit: z.number().int().min(1).max(10).default(5).describe('Maximum number of results to return'),
    }),
  }
);

/** All tools exported as an array — pass directly to model.bindTools() */
const ALL_FORM_TOOLS = [
  addFieldTool,
  addSectionTool,
  removeFieldTool,
  removeSectionTool,
  updateFieldOptionsTool,
  updateFieldTool,
  updateSectionTitleTool,
  updateTitleTool,
  updateDescriptionTool,
  setFieldValidationTool,
  addProcessRuleTool,
  addPageRuleTool,
  addOverrideCodeTool,
];

/** Knowledge base search tool for form filling */
const KB_SEARCH_TOOL = searchKnowledgeBaseTool;

/**
 * Execute a list of tool_call objects returned by the model and collect
 * the structured action payloads for the client.
 *
 * @param {Array<{name: string, args: object}>} toolCalls
 * @returns {Promise<Array>} actions array ready for the client
 */
async function executeToolCalls(toolCalls) {
  const toolMap = Object.fromEntries(ALL_FORM_TOOLS.map(t => [t.name, t]));
  const actions = [];

  for (const call of toolCalls) {
    const t = toolMap[call.name];
    if (!t) continue;
    // Run the tool (returns a confirmation string — we don't use it)
    await t.invoke(call.args);
    // Build the action object the client expects
    actions.push({ type: call.name, ...call.args });
  }

  return actions;
}

module.exports = { ALL_FORM_TOOLS, KB_SEARCH_TOOL, executeToolCalls };
