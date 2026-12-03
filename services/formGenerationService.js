/**
 * formGenerationService.js
 * ─────────────────────────────────────────────────────────────────────────────
 * Centralized, framework-agnostic logic for the "Form Builder Assistant".
 *
 * WHY THIS MODULE EXISTS
 * -----------------------------------------------------------------------------
 * The assistant is reached from two HTTP endpoints — plain chat (`chat`) and
 * document/image upload chat (`chatWithDocument`) in aiController.js. Both
 * need the exact same reliability guarantees:
 *   1. Conversational input ("Hi", "thanks", "what does this do?") must get a
 *      normal reply and must NEVER fabricate a form.
 *   2. A request to build/rebuild a form — however vague — must produce a
 *      consistent structure: related questions grouped into correctly named
 *      sections, no empty/duplicate sections, no question mistaken for a
 *      section, images treated one-section-per-image, section order preserved
 *      for documents.
 *   3. A request to make a targeted edit to an EXISTING form (add one field,
 *      remove a field, add a validation rule, add a process rule, register an
 *      override code, etc.) must keep using the richer incremental tool-
 *      calling flow — those capabilities have no equivalent in a single JSON
 *      form structure and must not regress.
 *
 * Earlier iterations tried to satisfy this with a heuristic bolted onto each
 * endpoint separately ("if the form has no fields yet AND this is the first
 * message, assume they want a form built"). That heuristic is scenario-
 * specific and fragile: it fires for "Hi" (a false positive) and stops
 * working the moment a form-building request isn't literally the first
 * message of a session (a false negative).
 *
 * This module replaces that heuristic with INTENT CLASSIFICATION performed
 * by the model itself, embedded in the same structured JSON contract it
 * already has to return. Every user turn — first or fiftieth — is classified
 * into exactly one of three intents (`chat`, `build_form`, `edit_form`), and
 * the caller (aiController.js) dispatches accordingly. All of the JSON
 * parsing / validation / normalization / action-conversion logic here is
 * pure (no network calls, no Express, no session state) so it is fully
 * unit-testable without a live GOOGLE_API_KEY — see formGenerationService.test.js.
 * ─────────────────────────────────────────────────────────────────────────────
 */

const { HumanMessage } = require('@langchain/core/messages');

/** Canonical set of field types supported by the form renderer. Single
 * source of truth — referenced by the prompt builder so the allowed-type
 * list is never duplicated/out-of-sync across prompts. */
const FIELD_TYPES = [
  'text', 'textarea', 'whole_number', 'decimal_number', 'currency', 'percentage',
  'email', 'email_confirm', 'password', 'password_confirm', 'phone', 'url',
  'radio_yes_no', 'radio_group', 'checkbox_single', 'checkbox_group', 'toggle_switch',
  'dropdown', 'multiselect', 'date', 'date_range', 'time', 'datetime', 'month', 'year',
  'file_upload', 'multiple_file_upload', 'image_upload', 'drag_drop_upload', 'doc_preview',
  'address', 'rich_text', 'comments', 'signature', 'slider', 'color_picker',
];

const VALID_INTENTS = ['chat', 'build_form', 'edit_form'];

/**
 * Build the single, centralized system prompt used for BOTH plain-text and
 * document/image-driven assistant turns. The model must first decide the
 * user's intent, then respond with the appropriate JSON shape.
 *
 * @param {object} params
 * @param {'text'|'document'} params.mode - Input modality
 * @param {number} [params.imageCount=0] - Number of images extracted (document mode)
 * @param {string} [params.docText] - Extracted document text (document mode)
 * @param {string} [params.formTitle] - Current form title, for context
 * @param {string} [params.formStructureSummary] - JSON summary of current sections/fields
 * @param {string} [params.kbContext] - Optional knowledge-base context text
 * @param {string} [params.historyText] - Optional prior conversation text
 * @returns {string} Complete system prompt text
 */
const buildAssistantPrompt = ({
  mode = 'text',
  imageCount = 0,
  docText = '',
  formTitle = 'Untitled',
  formStructureSummary = 'No sections yet.',
  kbContext = '',
  historyText = '',
}) => {
  const isDocument = mode === 'document';

  const groupingRule = isDocument && imageCount > 1
    ? `Multiple images (${imageCount}) were provided. Treat EACH image as EXACTLY ONE section, in the same order the images were given, titled from that image's visible content (e.g. a mockup screen name, a heading visible in the image, or "Section 1"/"Section 2" if no clear title is visible). Extract every field/question visible within an image into that image's own section. NEVER merge two images into one section and NEVER split one image's fields across multiple sections.`
    : `Group related fields into themed sections (e.g. "Personal Information", "Contact Details", "Employment History"). Never create a section for a single unrelated question — merge it into the most relevant existing/new section by theme.`;

  return `You are the "Form Builder Assistant" embedded in a form-building product. A user is chatting with you${isDocument ? ' and has attached a document/image' : ''}. On every turn you MUST first classify the user's intent, then respond in the exact JSON contract below. Return ONLY valid JSON — no markdown fences, no commentary before or after it.

INTENT CLASSIFICATION (choose exactly one):
- "chat": The message is a greeting, small talk, thanks, a question about the tool, or anything that is NOT a request to create/rebuild/edit a form (e.g. "Hi", "hello", "thanks!", "what can you do?", "how do I export this?"). For this intent, do NOT invent any sections or fields — respond only with a natural, friendly reply.
- "build_form": The user wants a form built or entirely rebuilt from a prompt${isDocument ? ' or the attached document/image(s)' : ''} — including vague requests like "make me a job application form" or "create a form for this". Produce the FULL form structure.
- "edit_form": The user wants a targeted change to the EXISTING form shown below (add/remove one field or section, add a validation rule, add a submission/page rule, register an override code, rename something, fill in a specific field's value, etc.) rather than a full rebuild. For this intent, do NOT produce a sections array — just classify it; a separate specialized process will perform the edit.

CURRENT FORM STATE (for classification context only):
Form title: "${formTitle}"
Sections and fields:
${formStructureSummary}
${kbContext || ''}
${historyText ? `\nConversation so far:\n${historyText}` : ''}

CRITICAL GROUPING RULES for "build_form" (follow strictly — these determine form quality):
1. Always generate the form structure in strict JSON with title, description, and sections.
2. For every request, infer the most appropriate sections and fields for that request — group related questions into the SAME section.
3. Avoid empty or duplicate sections. Never repeat the same section theme twice under different wording — merge instead.
4. Ensure every section contains at least one meaningful field; a section with zero fields must not be produced.
5. ${groupingRule}
6. For vague or short prompts, infer the most common, standard sections and fields an expert would include for that form type (prefer 3-6 sections with several related fields each over many single-field sections).
7. ${isDocument ? 'Extract fields from the visible document/image content and preserve the same order they appear in the source material.' : 'Order sections in a logical flow (e.g. personal info first, contact details next, then form-specific details, consent/submission last).'}
8. Infer sensible field types from context (see allowed list below) and mark obviously mandatory fields as required.
9. If any question or field belongs under a supplement/supplementary subsection, or is explicitly flagged as a supplement question, mark its "isSupplement" property as true (otherwise false or omit it).
${isDocument && docText ? `\n--- DOCUMENT TEXT CONTENT ---\n${docText}\n--- END ---` : ''}

Allowed field "type" values: ${FIELD_TYPES.join('|')}

Respond in EXACTLY ONE of these JSON shapes depending on the classified intent:

For "chat":
{ "intent": "chat", "reply": "Your natural-language reply here." }

For "build_form":
{
  "intent": "build_form",
  "reply": "One short sentence confirming what you built.",
  "title": "Form Title",
  "description": "One-sentence form description",
  "sections": [
    { "title": "Section Title", "fields": [ { "label": "Field Label", "type": "text", "required": true, "isSupplement": false, "options": [] } ] }
  ]
}

For "edit_form":
{ "intent": "edit_form", "reply": "Acknowledging the edit request (a specialized process will perform it)." }`;
};

/**
 * Parse a model's raw text response into a JSON object, tolerating common
 * formatting deviations (markdown code fences, leading/trailing prose).
 *
 * @param {string} rawContent - Raw text returned by the model
 * @returns {object} Parsed JSON object
 * @throws {Error} if no parsable JSON object can be found
 */
const parseModelJson = (rawContent) => {
  let content = (typeof rawContent === 'string' ? rawContent : '').trim();
  if (content.startsWith('```json')) {
    content = content.replace(/^```json/, '').replace(/```$/, '').trim();
  } else if (content.startsWith('```')) {
    content = content.replace(/^```/, '').replace(/```$/, '').trim();
  }

  try {
    return JSON.parse(content);
  } catch (_primaryParseError) { // eslint-disable-line no-unused-vars
    const match = content.match(/\{[\s\S]*\}/);
    if (!match) {
      throw new Error('AI did not return a parsable JSON object.');
    }
    return JSON.parse(match[0]);
  }
};

/**
 * Defensively validate/repair the classified intent from a parsed model
 * response. Never trusts the model blindly: if the declared intent
 * contradicts the payload shape (e.g. "chat" but sections were provided
 * anyway, or an invalid/missing intent string), infers the safest sensible
 * intent instead of propagating a malformed classification.
 *
 * @param {object} parsed - Result of parseModelJson()
 * @returns {'chat'|'build_form'|'edit_form'} Validated intent
 */
const validateClassification = (parsed) => {
  const declared = typeof parsed?.intent === 'string' ? parsed.intent.trim().toLowerCase() : '';
  const hasSections = Array.isArray(parsed?.sections) && parsed.sections.length > 0;

  if (VALID_INTENTS.includes(declared)) {
    // Guard against the model saying "chat" while still emitting sections —
    // if it did the work of producing a structure, honor that over the label.
    if (declared === 'chat' && hasSections) return 'build_form';
    return declared;
  }

  // No/invalid intent label: fall back to inferring from payload shape.
  return hasSections ? 'build_form' : 'chat';
};

/**
 * Normalize a raw AI-generated form structure: trims/defaults strings, drops
 * invalid fields, merges sections that share the same title (case-
 * insensitive), de-duplicates fields within a merged section, and removes
 * sections that end up with no valid fields — guaranteeing no empty or
 * duplicate sections ever reach the client.
 *
 * @param {object} raw - Parsed JSON from the model (title, description, sections)
 * @returns {{title: string, description: string, sections: Array<{title: string, fields: Array}>}}
 */
const normalizeGeneratedForm = (raw) => {
  const title = typeof raw?.title === 'string' ? raw.title.trim() : '';
  const description = typeof raw?.description === 'string' ? raw.description.trim() : '';
  const rawSections = Array.isArray(raw?.sections) ? raw.sections : [];

  const merged = [];
  const titleIndexMap = new Map();

  rawSections.forEach((s) => {
    const sectionTitle = (typeof s?.title === 'string' && s.title.trim()) || 'General Information';
    const key = sectionTitle.toLowerCase();
    const fields = Array.isArray(s?.fields) ? s.fields : [];

    const normalizedFields = fields
      .filter((f) => f && typeof f.label === 'string' && f.label.trim())
      .map((f) => ({
        label: f.label.trim(),
        type: typeof f.type === 'string' && FIELD_TYPES.includes(f.type.trim()) ? f.type.trim() : 'text',
        required: !!f.required,
        isSupplement: !!f.isSupplement,
        options: Array.isArray(f.options) ? f.options.filter((o) => typeof o === 'string' && o.trim()) : [],
      }));

    // Drop sections with no valid fields — guarantees no empty sections.
    if (normalizedFields.length === 0) return;

    if (titleIndexMap.has(key)) {
      const existingIdx = titleIndexMap.get(key);
      const existingLabels = new Set(merged[existingIdx].fields.map((f) => f.label.toLowerCase()));
      normalizedFields.forEach((f) => {
        if (!existingLabels.has(f.label.toLowerCase())) {
          merged[existingIdx].fields.push(f);
          existingLabels.add(f.label.toLowerCase());
        }
      });
    } else {
      titleIndexMap.set(key, merged.length);
      merged.push({ title: sectionTitle, fields: normalizedFields });
    }
  });

  return { title, description, sections: merged };
};

/**
 * Convert a normalized form structure into the ordered add_section /
 * add_field (and update_title / update_description) actions the client
 * already knows how to apply. Reuses pre-existing empty placeholder sections
 * (e.g. the FormBuilder's default "Untitled Section") via
 * update_section_title instead of appending a redundant new section.
 *
 * @param {{title: string, description: string, sections: Array}} formStructure
 * @param {Array} [existingSections] - Current formContext.sections (may be empty placeholders)
 * @returns {Array<object>} actions ready for executeToolCalls-style application on the client
 */
const structureToActions = (formStructure, existingSections = []) => {
  const actions = [];

  if (formStructure.title) actions.push({ type: 'update_title', title: formStructure.title });
  if (formStructure.description) actions.push({ type: 'update_description', description: formStructure.description });

  const allExistingAreEmpty = existingSections.length > 0 &&
    existingSections.every((s) => !s.fields || s.fields.length === 0);
  const reusableSectionCount = allExistingAreEmpty ? existingSections.length : 0;

  formStructure.sections.forEach((section, idx) => {
    if (idx < reusableSectionCount) {
      actions.push({ type: 'update_section_title', sectionIndex: idx, title: section.title });
    } else {
      actions.push({ type: 'add_section', title: section.title });
    }

    section.fields.forEach((field) => {
      actions.push({
        type: 'add_field',
        sectionIndex: idx,
        label: field.label,
        fieldType: field.type,
        required: field.required,
        options: field.options,
        isSupplement: !!field.isSupplement,
      });
    });
  });

  return actions;
};

/**
 * Serialize a form's sections/fields into a compact JSON summary string used
 * as classification/generation context in the prompt.
 *
 * @param {Array} sections - formContext.sections
 * @returns {string}
 */
const summarizeFormStructure = (sections) => {
  if (!Array.isArray(sections) || sections.length === 0) return 'No sections yet.';
  return JSON.stringify(
    sections.map((s, sIdx) => ({
      sectionIndex: sIdx,
      title: s.title,
      fields: (s.fields || []).map((f) => ({
        label: f.label,
        type: f.type,
        required: f.required,
        isSupplement: !!f.isSupplement,
        validation: f.validation && Object.keys(f.validation).length ? f.validation : undefined,
        options: f.options?.length ? f.options : undefined,
      })),
      pageRules: s.pageRules?.length ? s.pageRules : undefined,
    })),
    null, 2,
  );
};

/**
 * Single centralized entry point used by BOTH the plain-text chat endpoint
 * and the document/image upload chat endpoint. Classifies the user's intent
 * and, for "build_form", deterministically generates a normalized structure
 * translated into client-ready actions. For "chat"/"edit_form" no form
 * mutation is produced — the caller decides how to proceed (reply directly,
 * or fall through to the existing incremental tool-calling flow).
 *
 * @param {object} params
 * @param {object} params.model - A LangChain chat model instance exposing `.invoke(messages)`
 * @param {'text'|'document'} [params.mode='text'] - Input modality
 * @param {string} params.userInput - The user's message text
 * @param {Array<{mimetype:string, base64:string, name?:string}>} [params.docImages] - Extracted images (document mode)
 * @param {string} [params.docText] - Extracted document text (document mode)
 * @param {string} [params.formTitle] - Current form title
 * @param {Array} [params.existingSections] - Current form sections
 * @param {string} [params.kbContext] - Optional knowledge-base context text
 * @param {string} [params.historyText] - Optional prior conversation text
 * @returns {Promise<{intent: 'chat'|'build_form'|'edit_form', reply: string, actions: Array, title: string, description: string}>}
 * @throws {Error} if the model response cannot be parsed as JSON
 */
const generateAssistantResponse = async ({
  model,
  mode = 'text',
  userInput,
  docImages = [],
  docText = '',
  formTitle = 'Untitled',
  existingSections = [],
  kbContext = '',
  historyText = '',
}) => {
  if (!model || typeof model.invoke !== 'function') {
    throw new Error('generateAssistantResponse requires a model with an invoke() method.');
  }

  const systemPromptText = buildAssistantPrompt({
    mode,
    imageCount: docImages.length,
    docText,
    formTitle,
    formStructureSummary: summarizeFormStructure(existingSections),
    kbContext,
    historyText,
  });

  const instructionText = `${systemPromptText}\n\nUser's message: "${userInput}"\n\nClassify the intent and respond now, following the JSON contract exactly.`;

  let response;
  if (docImages.length > 0) {
    const contentParts = [{ type: 'text', text: instructionText }];
    docImages.forEach((img) => {
      contentParts.push({
        type: 'image_url',
        image_url: { url: `data:${img.mimetype};base64,${img.base64}` },
      });
    });
    response = await model.invoke([new HumanMessage({ content: contentParts })]);
  } else {
    response = await model.invoke([new HumanMessage(instructionText)]);
  }

  const rawParsed = parseModelJson(response.content);
  const intent = validateClassification(rawParsed);
  const reply = typeof rawParsed?.reply === 'string' && rawParsed.reply.trim()
    ? rawParsed.reply.trim()
    : '';

  if (intent !== 'build_form') {
    return { intent, reply, actions: [], title: '', description: '' };
  }

  const normalized = normalizeGeneratedForm(rawParsed);
  const actions = structureToActions(normalized, existingSections);
  return {
    intent,
    reply: reply || `I've built out "${normalized.title || 'your form'}".`,
    actions,
    title: normalized.title,
    description: normalized.description,
  };
};

module.exports = {
  FIELD_TYPES,
  VALID_INTENTS,
  buildAssistantPrompt,
  parseModelJson,
  validateClassification,
  normalizeGeneratedForm,
  structureToActions,
  summarizeFormStructure,
  generateAssistantResponse,
};
