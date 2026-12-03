const { ChatGoogleGenerativeAI } = require('@langchain/google-genai');
const { HumanMessage, SystemMessage } = require('@langchain/core/messages');
const { Form } = require('../models');
const { syncFormStructure } = require('./formController');
const { searchMilvus } = require('../services/milvus');
const { ALL_FORM_TOOLS, KB_SEARCH_TOOL, executeToolCalls } = require('../services/formTools');
const {
  generateAssistantResponse,
  parseModelJson,
  normalizeGeneratedForm,
  FIELD_TYPES,
} = require('../services/formGenerationService');
const pdfParse = require('pdf-parse');
const PDFParser = require('pdf2json');
const mammoth = require('mammoth');
const AdmZip = require('adm-zip');

// Simple in-memory session store (In production, use Redis or DB)
const sessions = new Map();

const getModel = (options = {}) => {
  if (!process.env.GOOGLE_API_KEY) {
    throw new Error('GOOGLE_API_KEY is not configured in environment variables');
  }
  const { temperature = 0.7 } = options;
  return new ChatGoogleGenerativeAI({
    apiKey: process.env.GOOGLE_API_KEY,
    modelName: 'gemini-2.5-pro',
    temperature,
    safetySettings: [
      {
        category: 'HARM_CATEGORY_HARASSMENT',
        threshold: 'BLOCK_NONE',
      },
      {
        category: 'HARM_CATEGORY_HATE_SPEECH',
        threshold: 'BLOCK_NONE',
      },
      {
        category: 'HARM_CATEGORY_SEXUALLY_EXPLICIT',
        threshold: 'BLOCK_NONE',
      },
      {
        category: 'HARM_CATEGORY_DANGEROUS_CONTENT',
        threshold: 'BLOCK_NONE',
      },
    ],
  });
};

const startIngestion = async (req, res) => {
  try {
    const { input } = req.body;
    const userId = req.user.id;
    const sessionId = Date.now().toString();
    
    // RAG: Search knowledge base
    const relevantKnowledge = await searchMilvus(input, userId);
    const knowledgeContext = relevantKnowledge.length > 0 
      ? `Relevant information from your knowledge base:\n${relevantKnowledge.map(k => `- ${k.content}`).join('\n')}\n\n`
      : '';

    const model = getModel();

    const systemPrompt = `You are an AI Form Assistant. Your goal is to help the user create a comprehensive form.
${knowledgeContext}Based on the user's input: "${input}", analyze the requirements and ask 2-3 clarifying questions to understand the required sections and fields better. 
Incorporate any relevant details from the knowledge base provided above if they apply to the form being created.`;

    const response = await model.invoke(systemPrompt);

    sessions.set(sessionId, { 
      history: [
        { role: 'system', content: systemPrompt },
        { role: 'assistant', content: response.content }
      ],
      phase: 'clarification', 
      userId 
    });

    res.json({
      sessionId,
      message: response.content,
      phase: 'clarification'
    });
  } catch (error) {
    console.error('AI Ingestion Error:', error);
    console.error('Error details:', error.stack);
    res.status(500).json({ error: error.message || 'An error occurred while starting the form creation' });
  }
};

const clarify = async (req, res) => {
  try {
    const { sessionId, input } = req.body;
    const session = sessions.get(sessionId);
    if (!session) return res.status(404).json({ error: 'Session not found' });

    const model = getModel();
    
    // Build conversation history
    const conversationHistory = session.history.map(msg => 
      `${msg.role === 'system' ? 'System' : msg.role === 'user' ? 'User' : 'Assistant'}: ${msg.content}`
    ).join('\n');

    const fullPrompt = `${conversationHistory}\n\nUser: ${input}\n\nProvide a helpful response to continue the form creation process.`;

    const response = await model.invoke(fullPrompt);
    
    // Store in history
    session.history.push({ role: 'user', content: input });
    session.history.push({ role: 'assistant', content: response.content });

    res.json({
      message: response.content,
      phase: 'clarification'
    });
  } catch (error) {
    console.error('AI Clarify Error:', error);
    console.error('Error details:', error.stack);
    res.status(500).json({ error: error.message || 'An error occurred during clarification' });
  }
};

const generateOutline = async (req, res) => {
  try {
    const { sessionId } = req.body;
    const session = sessions.get(sessionId);
    if (!session) return res.status(404).json({ error: 'Session not found' });

    // Build conversation history
    const conversationHistory = session.history.map(msg =>
      `${msg.role === 'system' ? 'System' : msg.role === 'user' ? 'User' : 'Assistant'}: ${msg.content}`
    ).join('\n');

    const model = getModel({ temperature: 0.3 });

    // Centralized JSON parsing (parseModelJson) is used here instead of
    // LangChain's StructuredOutputParser so this step follows the same
    // grouping rules and resilient-parsing contract as the rest of the
    // form-generation pipeline (chat, chatWithDocument, generateForm).
    const prompt = `Based on the following conversation, propose a high-level outline for a form.

Conversation:
${conversationHistory}

GROUPING RULES (follow strictly):
1. Propose sections that group related questions by theme (e.g. "Personal Information", "Contact Details") — never propose a section for a single unrelated question.
2. Avoid empty or duplicate sections — do not repeat the same theme twice under different wording.
3. For vague or short conversations, infer a standard, sensible outline for the type of form being requested.

Return ONLY a valid JSON object with this exact structure, and nothing else:
{
  "title": "Form Title",
  "description": "Brief description of the form",
  "sections": [
    { "title": "Section Title", "purpose": "Brief purpose of this section" }
  ]
}`;

    const response = await model.invoke(prompt);

    let outline;
    try {
      outline = parseModelJson(response.content);
    } catch (parseError) {
      console.error('AI Outline JSON parsing error:', parseError);
      throw new Error('AI failed to generate a valid outline.');
    }

    // Normalize: drop empty/duplicate section titles, guarantee at least one.
    const seenTitles = new Set();
    const sections = Array.isArray(outline?.sections) ? outline.sections : [];
    outline = {
      title: typeof outline?.title === 'string' && outline.title.trim() ? outline.title.trim() : 'Untitled Form',
      description: typeof outline?.description === 'string' ? outline.description.trim() : '',
      sections: sections
        .filter(s => typeof s?.title === 'string' && s.title.trim())
        .filter(s => {
          const key = s.title.trim().toLowerCase();
          if (seenTitles.has(key)) return false;
          seenTitles.add(key);
          return true;
        })
        .map(s => ({ title: s.title.trim(), purpose: typeof s.purpose === 'string' ? s.purpose.trim() : '' })),
    };
    if (outline.sections.length === 0) {
      outline.sections.push({ title: 'General Information', purpose: 'General questions for this form.' });
    }

    session.outline = outline;
    session.phase = 'outline';
    sessions.set(sessionId, session);

    res.json({ outline, phase: 'outline' });
  } catch (error) {
    console.error('AI Outline Error:', error);
    console.error('Error details:', error.stack);
    res.status(500).json({ error: error.message || 'An error occurred while generating the outline' });
  }
};

const generateForm = async (req, res) => {
  try {
    const { sessionId, approvedOutline } = req.body;
    const session = sessions.get(sessionId);
    if (!session) return res.status(404).json({ error: 'Session not found' });

    // Build conversation history
    const conversationHistory = session.history.map(msg => 
      `${msg.role === 'system' ? 'System' : msg.role === 'user' ? 'User' : 'Assistant'}: ${msg.content}`
    ).join('\n');
    
    const model = getModel({ temperature: 0.2 });

    const prompt = `Based on the conversation and the approved outline below, generate the full form structure in JSON format.

Approved Outline:
${JSON.stringify(approvedOutline || session.outline)}

Conversation History:
${conversationHistory}

CRITICAL GROUPING RULES (follow strictly — these determine form quality):
1. Group related questions into the SAME section by theme. Never create a section for a single unrelated question.
2. Avoid empty or duplicate sections — never repeat the same section theme twice under different wording.
3. Ensure every section contains at least one meaningful field.
4. Preserve the order and intent of the approved outline above.

The output must be a valid JSON object with the following structure:
{
  "title": "Form Title",
  "description": "Form Description",
  "sections": [
    {
      "title": "Section Title",
      "fields": [
        {
          "label": "Field Label",
          "type": "${FIELD_TYPES.join('|')}",
          "required": true/false,
          "options": [] (only for select/checkbox)
        }
      ]
    }
  ]
}

Return ONLY the JSON.`;

    const response = await model.invoke(prompt);

    let rawFormStructure;
    try {
      rawFormStructure = parseModelJson(response.content);
    } catch (parseError) {
      console.error('AI JSON parsing error:', parseError);
      console.error('Failed to parse AI response as JSON:', response.content);
      throw new Error('AI failed to generate a valid form structure.');
    }

    // Normalize via the same centralized pipeline used by the chat assistant —
    // guarantees no empty/duplicate sections and validated field types here too.
    const formStructure = normalizeGeneratedForm(rawFormStructure);
    if (formStructure.sections.length === 0) {
      throw new Error('AI failed to generate a valid form structure with at least one section.');
    }

    // Create form in database
    const form = await Form.create({
      title: formStructure.title,
      description: formStructure.description,
      structure: { sections: formStructure.sections },
      creatorId: session.userId
    });



    const synced = await syncFormStructure(form.id, formStructure, [], formStructure.title);
    form.structure = synced.structure;
    await form.save();

    sessions.delete(sessionId);

    res.json({ formId: form.id, structure: synced.structure });
  } catch (error) {
    console.error('AI Generation Error:', error);
    res.status(500).json({ error: error.message });
  }
};

const autoFill = async (req, res) => {
  try {
    const { formStructure, contextText } = req.body;
    const userId = req.user.id;
    
    const fields = flattenFields(formStructure);
    // Search KB for content related to these fields
    const kbResults = await searchMilvus(JSON.stringify(fields.map(f => f.label)), userId, 10);
    const kbContext = kbResults.map(k => k.content).join('\n');
    const docContext = contextText ? `\nDocument context: ${contextText}` : '';

    const model = getModel();
    const prompt = `You are an AI assistant helping to fill a form. 
    Based on the context provided, extract the most likely values for each field. 
    Also, identify the source for each value (either 'kb' for knowledge base or 'doc' for document context).
    
    Knowledge Base Context:
    ${kbContext}
    
    Document Context:
    ${docContext}
    
    Fields:
    ${JSON.stringify(fields)}
    
    Return a JSON object where keys are the EXACT field IDs provided in the 'Fields' array above, and values are objects containing 'value' and 'source'.
    Example: { "uuid-1234": { "value": "John Doe", "source": "kb" } }
    If a value is not found for a field ID, omit it from the object.
    Return ONLY the JSON.`;

    const response = await model.invoke(prompt);

    let results = {};
    try {
      results = parseModelJson(response.content);
    } catch (parseError) {
      console.error('Auto-fill JSON parsing error:', parseError);
      // Non-fatal: return an empty result set rather than failing the request,
      // since a partial/unfilled form is still usable by the user.
      results = {};
    }

    res.json({ results });
  } catch (error) {
    console.error('Auto-fill Error:', error);
    res.status(500).json({ error: error.message });
  }
};

const chat = async (req, res) => {
  try {
    const { sessionId, input, currentField, formContext, currentSectionIndex } = req.body;
    let session = sessions.get(sessionId);

    if (!session) {
      session = { userId: req.user.id, history: [] };
      sessions.set(sessionId, session);
    }

    const defaultSectionIndex = currentSectionIndex !== undefined ? Number(currentSectionIndex) : 0;

    // ── Build full form context ──────────────────────────────────────────────
    const fieldInfo = currentField ? `\nFocused field: "${currentField.label}" (${currentField.type}).` : '';
    const kbResults = await searchMilvus(input, session.userId, 3);
    const kbContext = kbResults.length > 0 ? `\nKnowledge base context:\n${kbResults.map(k => k.content).join('\n')}` : '';
    const history   = session.history.map(m => `${m.role === 'user' ? 'User' : 'Assistant'}: ${m.content}`).join('\n');

    // Serialize the complete form structure so the AI knows every section,
    // field label, type, required flag, and existing validation constraints.
    const formStructureSummary = formContext?.sections
      ? JSON.stringify(
          formContext.sections.map((s, sIdx) => ({
            sectionIndex: sIdx,
            title: s.title,
            fields: (s.fields || []).map(f => ({
              label: f.label,
              type: f.type,
              required: f.required,
              isSupplement: !!f.isSupplement,
              validation: f.validation && Object.keys(f.validation).length ? f.validation : undefined,
              options: f.options?.length ? f.options : undefined,
            })),
            pageRules: s.pageRules?.length ? s.pageRules : undefined,
          })),
          null, 2
        )
      : 'No sections yet.';

    const processRulesSummary = formContext?.validationRules?.length
      ? `\nExisting process-level rules:\n${JSON.stringify(formContext.validationRules, null, 2)}`
      : '';

    const overrideCodesSummary = formContext?.overrideCodes?.length
      ? `\nExisting override codes:\n${JSON.stringify(formContext.overrideCodes, null, 2)}`
      : '';

    // ── System prompt ────────────────────────────────────────────────────────
    const systemPrompt = `You are an AI Form Builder assistant. Use the provided tools to modify the form based on the user's request.

Form title: "${formContext?.title || 'Untitled'}"
Active section index: ${defaultSectionIndex}
${fieldInfo}
Full form structure (all sections and fields):
${formStructureSummary}
${processRulesSummary}${overrideCodesSummary}
${kbContext}
${history ? `\nConversation so far:\n${history}` : ''}

Rules:
- Default sectionIndex is ${defaultSectionIndex} unless the user specifies another section.
- fieldId must always be the exact field label as shown in the form structure above (e.g. "Full Name") — never a UUID.
- For select/radio/checkbox fields, always include an options array.
- You may call multiple tools in one turn.
- After calling tools, reply with a brief natural-language confirmation.
- Use add_field to add a new field, remove_field to delete a field.
- Use add_section to add a new section, remove_section to delete a section (cannot remove the last section).
- When adding sections, group related fields into the SAME section by theme — never create a new section for a single question/field unless it is genuinely unrelated to every existing section.
- Use set_field_validation to add constraints (min/max length, numeric range, date range, regex) to a specific field.
- Use add_process_rule to add a submission-gating rule (runs at final submit). Use severity "error" to hard-block or "warning" to allow manager override.
- Use add_page_rule to add a cross-field check that must pass before the user can advance to the next section.
- Use add_override_code to register a manager code that satisfies a specific warning-severity process rule.
- If the user asks to add or mark a question as supplemental, a supplement field, or "in supplement field part" / "under supplement section" / "as supplementary question", make sure to set the isSupplement property to true on the add_field or update_field tool call.`;

    // ── Centralized intent classification + structured generation ─────────
    // Every chat turn is classified via the shared formGenerationService
    // (chat / build_form / edit_form) instead of a "first message + empty
    // form" heuristic. This is what makes "Hi" get a plain reply instead of
    // fabricating a form, while a form-building request (vague or detailed,
    // first message or the tenth) reliably produces a well-grouped structure
    // with no empty/duplicate/misclassified sections. Only "edit_form" falls
    // through to the richer incremental tool-calling flow below, which
    // remains fully intact for targeted edits, validation rules, process
    // rules, and override codes.
    try {
      const genModel = getModel({ temperature: 0.2 });
      const assistantResult = await generateAssistantResponse({
        model: genModel,
        mode: 'text',
        userInput: input,
        formTitle: formContext?.title || 'Untitled',
        existingSections: formContext?.sections || [],
        kbContext,
        historyText: history,
      });

      if (assistantResult.intent !== 'edit_form') {
        session.history.push({ role: 'user', content: input });
        session.history.push({ role: 'assistant', content: assistantResult.reply });
        if (session.history.length > 10) session.history = session.history.slice(-10);

        return res.json({
          message: assistantResult.reply,
          actions: assistantResult.actions,
          source: assistantResult.intent === 'build_form' && kbResults.length > 0 ? 'kb' : (assistantResult.intent === 'build_form' ? 'ai' : 'chat'),
        });
      }
      // intent === 'edit_form' → fall through to the tool-calling flow below.
    } catch (classificationError) {
      console.error('[AI Chat] Intent classification/generation failed, falling back to tool-calling flow:', classificationError.message);
    }


    // ── Bind tools to model and invoke ───────────────────────────────────────
    const model       = getModel();
    const modelWithTools = model.bindTools(ALL_FORM_TOOLS);

    const response = await modelWithTools.invoke([
      new SystemMessage(systemPrompt),
      new HumanMessage(input),
    ]);

    // ── Collect tool calls ───────────────────────────────────────────────────
    const toolCalls = response.tool_calls ?? [];
    console.log('[AI Chat] Tool calls:', JSON.stringify(toolCalls, null, 2));

    const actions = await executeToolCalls(toolCalls);

    // Extract the text reply (may be empty if model only called tools)
    const messageContent = typeof response.content === 'string' && response.content.trim()
      ? response.content.trim()
      : actions.length > 0
        ? `Done — applied ${actions.length} change(s) to your form.`
        : 'How can I help with your form?';

    // ── Persist history ──────────────────────────────────────────────────────
    session.history.push({ role: 'user', content: input });
    session.history.push({ role: 'assistant', content: messageContent });
    if (session.history.length > 10) session.history = session.history.slice(-10);

    res.json({
      message: messageContent,
      actions,
      source: kbResults.length > 0 ? 'kb' : 'ai',
    });
  } catch (error) {
    console.error('AI Chat Error:', error);
    res.status(500).json({ error: error.message || 'An error occurred while processing your request' });
  }
};

const suggestField = async (req, res) => {
  try {
    const { fieldLabel } = req.body;
    const model = getModel();
    
    const prompt = `You are an AI Form Builder assistant.
    A user is adding a field with the label: "${fieldLabel}".
    Suggest the most appropriate field type and validation rules (regex pattern, min, max) for this field.

    Available field types: ${FIELD_TYPES.join(', ')}

    Return a JSON object with the following structure:
    {
      "type": "suggested type",
      "validation": {
        "regex": "regex pattern if applicable",
        "message": "error message if validation fails",
        "min": number or null,
        "max": number or null
      },
      "reasoning": "brief explanation of why these were suggested"
    }

    Return ONLY the JSON.`;

    const response = await model.invoke(prompt);

    let suggestions = {};
    try {
      suggestions = parseModelJson(response.content);
    } catch (parseError) {
      console.error('Field suggestion JSON parsing error:', parseError);
      throw new Error('AI failed to generate a valid field suggestion.');
    }

    // Guard against the model inventing a type outside the canonical list.
    if (typeof suggestions.type !== 'string' || !FIELD_TYPES.includes(suggestions.type.trim())) {
      suggestions.type = 'text';
    }

    res.json(suggestions);
  } catch (error) {
    console.error('Field Suggestion Error:', error);
    res.status(500).json({ error: error.message });
  }
};

const extractImagesFromDocx = (buffer) => {
  try {
    const zip = new AdmZip(buffer);
    const zipEntries = zip.getEntries();
    const images = [];

    for (const entry of zipEntries) {
      if (entry.entryName.startsWith('word/media/')) {
        const name = entry.name;
        const ext = name.split('.').pop().toLowerCase();
        if (['png', 'jpg', 'jpeg', 'gif', 'bmp', 'webp'].includes(ext)) {
          let mimetype = `image/${ext}`;
          if (ext === 'jpg') mimetype = 'image/jpeg';
          
          images.push({
            name,
            mimetype,
            base64: entry.getData().toString('base64')
          });
        }
      }
    }
    return images;
  } catch (err) {
    console.error('Error extracting images from docx:', err);
    return [];
  }
};

// Extract plain text from uploaded file buffer
const extractPdfWithFallback = (buffer) => {
  // Try pdf-parse first, fall back to pdf2json on malformed PDFs
  return pdfParse(buffer).then(data => data.text).catch(() => {
    return new Promise((resolve, reject) => {
      const parser = new PDFParser(null, true);
      parser.on('pdfParser_dataReady', () => {
        resolve(parser.getRawTextContent());
      });
      parser.on('pdfParser_dataError', (err) => {
        reject(new Error(err.parserError || 'PDF parsing failed'));
      });
      parser.parseBuffer(buffer);
    });
  });
};

const extractTextFromFile = async (buffer, mimetype, originalname) => {
  // Handle images - return buffer info for vision processing
  if (mimetype.startsWith('image/')) {
    return {
      text: '[Image uploaded - will be analyzed by vision model]',
      images: [{
        mimetype: mimetype,
        base64: buffer.toString('base64'),
        name: originalname
      }]
    };
  }
  
  // Handle HTML files
  if (mimetype === 'text/html' || originalname.endsWith('.html') || originalname.endsWith('.htm')) {
    return {
      text: buffer.toString('utf-8'),
      images: []
    };
  }
  
  if (mimetype === 'application/pdf') {
    const text = await extractPdfWithFallback(buffer);
    return {
      text,
      images: []
    };
  }
  if (
    mimetype === 'application/msword' ||
    mimetype === 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'
  ) {
    const result = await mammoth.extractRawText({ buffer });
    let images = [];
    if (mimetype === 'application/vnd.openxmlformats-officedocument.wordprocessingml.document') {
      images = extractImagesFromDocx(buffer);
    }
    return {
      text: result.value,
      images
    };
  }
  // Markdown / plain text
  return {
    text: buffer.toString('utf-8'),
    images: []
  };
};
const chatWithDocument = async (req, res) => {
  try {
    const { sessionId, input, currentField, formContext, currentSectionIndex } = req.body;
    const file = req.file;
    
    if (!file) {
      return res.status(400).json({ error: 'No document uploaded' });
    }

    // ── Extract document text and images ─────────────────────────────────────
    let docText = '';
    let docImages = [];
    try {
      const extracted = await extractTextFromFile(file.buffer, file.mimetype, file.originalname);
      docText = extracted.text || '';
      docImages = extracted.images || [];
      if (docText.length > 8000) {
        docText = docText.slice(0, 8000) + '\n[Document truncated for length]';
      }
    } catch (extractErr) {
      console.error('Document extraction error:', extractErr);
      return res.status(422).json({ error: 'Could not extract text from the uploaded document.' });
    }

    let session = sessions.get(sessionId);
    if (!session) {
      session = { userId: req.user.id, history: [] };
      sessions.set(sessionId, session);
    }

    const defaultSectionIndex = currentSectionIndex !== undefined ? parseInt(currentSectionIndex, 10) : 0;

    // ── Parse multipart fields (they arrive as strings) ──────────────────────
    let parsedFormContext = formContext;
    if (typeof formContext === 'string') {
      try { parsedFormContext = JSON.parse(formContext); } catch (_) { parsedFormContext = null; }
    }
    let parsedCurrentField = currentField;
    if (typeof currentField === 'string') {
      try { parsedCurrentField = JSON.parse(currentField); } catch (_) { parsedCurrentField = null; }
    }

    // ── Build context strings ────────────────────────────────────────────────
    const fieldInfo = parsedCurrentField ? `\nFocused field: "${parsedCurrentField.label}" (${parsedCurrentField.type}).` : '';
    
    // Skip Milvus search for standalone images
    let kbContext = '';
    const isStandaloneImage = file.mimetype.startsWith('image/');
    if (!isStandaloneImage) {
      try {
        const kbResults = await searchMilvus(input || docText.slice(0, 500), session.userId, 3);
        kbContext = kbResults.length > 0 ? `\nKnowledge base:\n${kbResults.map(k => k.content).join('\n')}` : '';
      } catch (err) {
        console.error('Milvus search error (non-fatal):', err.message);
        // Continue without KB context
      }
    }
    
    const history = session.history.map(m => `${m.role === 'user' ? 'User' : 'Assistant'}: ${m.content}`).join('\n');

    const formStructureSummary = parsedFormContext?.sections
      ? JSON.stringify(
          parsedFormContext.sections.map((s, sIdx) => ({
            sectionIndex: sIdx,
            title: s.title,
            fields: (s.fields || []).map(f => ({
              label: f.label,
              type: f.type,
              required: f.required,
              isSupplement: !!f.isSupplement,
              validation: f.validation && Object.keys(f.validation).length ? f.validation : undefined,
              options: f.options?.length ? f.options : undefined,
            })),
            pageRules: s.pageRules?.length ? s.pageRules : undefined,
          })),
          null, 2
        )
      : 'No sections yet';

    const processRulesSummary = parsedFormContext?.validationRules?.length
      ? `\nExisting process-level rules:\n${JSON.stringify(parsedFormContext.validationRules, null, 2)}`
      : '';

    const userMessage = input || 'Please analyse this document and help me with my form.';

    // ── Centralized intent classification + structured generation ─────────
    // Every document-chat turn is classified via the shared
    // formGenerationService (chat / build_form / edit_form) instead of a
    // "first message + empty form" heuristic, so a message like "Hi" or a
    // question never fabricates a form, while a form-building request is
    // handled identically here and in the plain-text chat() below. Only
    // "edit_form" falls through to the richer incremental tool-calling flow,
    // which remains fully intact for detailed/targeted edits.
    try {
      const genModel = getModel({ temperature: 0.2 });
      const assistantResult = await generateAssistantResponse({
        model: genModel,
        mode: 'document',
        userInput: userMessage,
        docImages,
        docText,
        formTitle: parsedFormContext?.title || 'Untitled',
        existingSections: parsedFormContext?.sections || [],
        kbContext,
        historyText: history,
      });

      if (assistantResult.intent !== 'edit_form') {
        session.history.push({ role: 'user', content: `[Uploaded: ${file.originalname}] ${userMessage}` });
        session.history.push({ role: 'assistant', content: assistantResult.reply });
        if (session.history.length > 10) session.history = session.history.slice(-10);

        return res.json({
          message: assistantResult.reply,
          actions: assistantResult.actions,
          source: assistantResult.intent === 'build_form' ? 'document' : 'chat',
        });
      }
      // intent === 'edit_form' → fall through to the tool-calling flow below.
    } catch (classificationError) {
      console.error('[AI Doc Chat] Intent classification/generation failed, falling back to tool-calling flow:', classificationError.message);
    }

    const imageDescriptions = docImages.length > 0
      ? `\n--- ATTACHED IMAGES: ---
We have extracted ${docImages.length} image(s) from the document: ${docImages.map(img => img.name).join(', ')}.
These image(s) are attached to this message and are visible to you. Please analyze them for form structures, mockup designs, layout, or field data.
--- END ---`
      : '';

    // ── System prompt ────────────────────────────────────────────────────────
    const systemPrompt = `You are an AI Form Builder assistant. The user has uploaded a document: "${file.originalname}".

Form title: "${parsedFormContext?.title || 'Untitled'}"
Active section index: ${defaultSectionIndex}
${fieldInfo}
Full form structure (all sections and fields):
${formStructureSummary}
${processRulesSummary}
${kbContext}
${history ? `\nConversation so far:\n${history}` : ''}

--- DOCUMENT TEXT CONTENT ---
${docText}
--- END ---
${imageDescriptions}

Instructions:
- If the form already has fields, use update_field (with a "value" argument) to fill them from the document text or attached images.
- If the form has no fields yet, use add_section and add_field to build the form structure from the document structure and design.
- Group related fields into the SAME section by theme (e.g. "Full Name", "Date of Birth" -> "Personal Information"; "Email", "Phone" -> "Contact Details"). NEVER create a new section for a single field — a section must contain at least 2 related fields unless the document truly has only one field overall. Do not create duplicate sections for the same theme.
${docImages.length > 1 ? `- Multiple images (${docImages.length}) were extracted from this document: treat EACH image as EXACTLY ONE section, in order, using a title inferred from that image's content. Extract every field visible in an image into that image's own section — never merge two images into one section or split one image's fields across sections.` : ''}
${docText.includes('<form') || docText.includes('<input') || docText.includes('<select') || docText.includes('<textarea') ? '- For HTML documents: Extract form structure from HTML tags (form, input, select, textarea, label, etc.) and create corresponding fields.' : ''}
- Use remove_field to delete a field, remove_section to delete a section (cannot remove the last section).
- Default sectionIndex is ${defaultSectionIndex}.
- fieldId must be the exact field label as shown in the form structure above — never a UUID.
- If the document structure, attached images, or user indicates that certain fields/questions are supplemental, supplementary, or are under a "Supplement Section" / "Supplement Part" / "Supplement Field Part" / "Supplement questions", make sure to set the isSupplement property to true on the add_field or update_field tool call.
- You may call multiple tools in one turn.
- Use set_field_validation to add constraints to a field (min/max length, numeric range, date range, regex).
- Use add_process_rule to add a submission-gating rule with severity "error" (hard block) or "warning" (overridable).
- Use add_page_rule to add a cross-field check enforced before advancing to the next section.
- After calling tools, reply with a brief confirmation.`;

    // ── Invoke model with tools ──────────────────────────────────────────────
    const model = getModel();
    const modelWithTools = model.bindTools(ALL_FORM_TOOLS);

    // Build message content - include image if present
    let response;
    if (docImages.length > 0) {
      // Create multimodal content
      const contentParts = [
        { type: 'text', text: `${systemPrompt}\n\n${userMessage}` }
      ];
      
      docImages.forEach(img => {
        contentParts.push({
          type: 'image_url',
          image_url: {
            url: `data:${img.mimetype};base64,${img.base64}`
          }
        });
      });

      const humanMessageContent = new HumanMessage({ content: contentParts });
      response = await modelWithTools.invoke([humanMessageContent]);
    } else {
      // For text-only documents, use standard format
      response = await modelWithTools.invoke([
        new SystemMessage(systemPrompt),
        new HumanMessage(userMessage),
      ]);
    }

    const toolCalls = response.tool_calls ?? [];
    console.log('[AI Doc Chat] Tool calls:', JSON.stringify(toolCalls, null, 2));

    const actions = await executeToolCalls(toolCalls);

    const responseMessage = typeof response.content === 'string' && response.content.trim()
      ? response.content.trim()
      : actions.length > 0
        ? `Applied ${actions.length} change(s) from "${file.originalname}".`
        : 'Document processed.';

    session.history.push({ role: 'user', content: `[Uploaded: ${file.originalname}] ${userMessage}` });
    session.history.push({ role: 'assistant', content: responseMessage });
    if (session.history.length > 10) session.history = session.history.slice(-10);

    res.json({ message: responseMessage, actions, source: 'document' });
  } catch (error) {
    console.error('AI Chat With Document Error:', error);
    res.status(500).json({ error: error.message || 'An error occurred while processing the document' });
  }
};

// ─────────────────────────────────────────────────────────────────────────────
// Form Filler Copilot – conversational filling (text + KB + document)
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Build a flat list of { id, label, type } from a form structure object.
 */
const flattenFields = (formStructure) => {
  const fields = [];
  const sections = formStructure?.sections || formStructure?.Sections || [];
  sections.forEach((s) => {
    (s.fields || s.Fields || []).forEach((f) => {
      fields.push({ id: f.id || f.label, label: f.label, type: f.type });
    });
  });
  return fields;
};

/**
 * Normalize a raw "fills" object from a parsed AI response into a
 * consistent { fieldId: { value, source } } map, defaulting the source
 * for any entry that omits one. Tolerates missing/malformed input.
 *
 * @param {object} rawFills - The `fills` property from a parsed model response
 * @param {string} defaultSource - Fallback source label (e.g. 'user', 'kb', 'document')
 * @returns {object} Normalized fills map
 */
const normalizeFills = (rawFills, defaultSource) => {
  const fills = {};
  if (!rawFills || typeof rawFills !== 'object') return fills;
  Object.entries(rawFills).forEach(([key, entry]) => {
    if (entry && typeof entry === 'object' && 'value' in entry) {
      fills[key] = { value: entry.value, source: entry.source || defaultSource };
    } else if (entry !== null && entry !== undefined && entry !== '') {
      fills[key] = { value: String(entry), source: defaultSource };
    }
  });
  return fills;
};

const fillerChat = async (req, res) => {
  try {
    const { sessionId, input, formStructure, currentSectionIndex, activeField, currentFormData, primaryData, usePrimaryData, useKnowledgeBase } = req.body;
    const userId = req.user.id;

    let session = sessions.get(sessionId);
    if (!session) {
      session = { userId, history: [] };
      sessions.set(sessionId, session);
    }

    const sections = formStructure?.sections || formStructure?.Sections || [];

    // Build a labelled list of all fields across all sections
    const allSectionFields = sections.map((s, i) => ({
      section: s.title || `Section ${i + 1}`,
      fields: (s.fields || s.Fields || []).map((f) => ({
        id: f.id || f.label,
        label: f.label,
        type: f.type,
        required: f.required,
        options: f.options,
      }))
    }));

    // Identify unfilled fields based on current form data
    const unfilledFields = [];
    allSectionFields.forEach(section => {
      section.fields.forEach(field => {
        const currentValue = currentFormData?.[field.id];
        if (!currentValue || currentValue.toString().trim() === '') {
          unfilledFields.push({ ...field, section: section.section });
        }
      });
    });

    const history = session.history.map((m) => `${m.role === 'user' ? 'User' : 'Assistant'}: ${m.content}`).join('\n');
    const isInitialGreeting = !input || input.trim() === '';

    // Build primary data context only if explicitly requested
    const primaryDataContext = (usePrimaryData && primaryData) ? `
PRIMARY USER DATA (Use this as the FIRST source of information):
${JSON.stringify(primaryData, null, 2)}

IMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above.
` : '';

    // Only bind tools if explicitly requested
    const tools = [];
    if (useKnowledgeBase) tools.push(KB_SEARCH_TOOL);
    const model = tools.length > 0 ? getModel().bindTools(tools) : getModel();

    let prompt;
    if (isInitialGreeting) {
      // Agent initiates the conversation proactively - simple greeting only
      prompt = `You are a friendly AI assistant helping a user fill out a form through natural conversation.

All form fields grouped by section:
${JSON.stringify(allSectionFields)}

Unfilled fields (${unfilledFields.length} total):
${JSON.stringify(unfilledFields)}

Instructions:
- This is the START of the conversation. Greet the user warmly and briefly.
- Tell them you're here to help fill out the form.
- Mention they can provide information by typing, or use the "Fill from Profile & KB" button for automatic filling.
- DO NOT fill any fields yet - just greet and wait for their input.
- Return a JSON object with:
  1. "message": your greeting message
  2. "fills": {} (empty object)
  3. "nextQuestion": true

Example:
{
  "message": "Hi! I'm here to help you fill out this form. You can answer the questions as we go, or click 'Fill from Profile & KB' to auto-fill from your saved information. What would you like to do?",
  "fills": {},
  "nextQuestion": true
}`;
    } else {
      // Agent responds and drives to the next question
      let instructions = '- Extract values from the user\'s response for any fields you can identify.\n';
      
      if (usePrimaryData) {
        instructions += '- FIRST PRIORITY: Check if any unfilled fields can be filled from PRIMARY USER DATA.\n';
      }
      
      if (useKnowledgeBase) {
        instructions += '- SECOND PRIORITY: For remaining unfilled fields, use search_knowledge_base to look for information.\n';
      }
      
      instructions += '- Acknowledge what you filled naturally.\n';
      instructions += '- Then ask about the NEXT unfilled fields.\n';
      instructions += '- If all fields are now filled, congratulate the user.\n';
      instructions += '- For select/dropdown fields, mention the available options.\n';
      
      const sources = [];
      if (usePrimaryData) sources.push('"primary"');
      if (useKnowledgeBase) sources.push('"kb"');
      sources.push('"user"');
      
      instructions += `- Use source: ${sources.join(' for PRIMARY DATA, ')} for user responses.\n`;

      prompt = `You are a friendly AI assistant helping a user fill out a form through natural conversation.

${primaryDataContext}
${useKnowledgeBase ? 'You have access to a tool called "search_knowledge_base" that lets you search the user\'s knowledge base for information.' : ''}

${history ? `Conversation so far:\n${history}\n` : ''}
User's latest response: "${input}"

All form fields grouped by section:
${JSON.stringify(allSectionFields)}

Unfilled fields (${unfilledFields.length} remaining):
${JSON.stringify(unfilledFields)}

Instructions:
${instructions}
- Return a JSON object with:
  1. "message": your acknowledgment + next question
  2. "fills": object where keys are EXACT field IDs and values are { "value": "...", "source": ${sources.join('|')} }
  3. "nextQuestion": true if more fields remain, false if complete

Example:
{
  "message": "Got it! I've noted your name as John Doe. Now, what's your email address?",
  "fills": {
    "Full Name": { "value": "John Doe", "source": "user" }
  },
  "nextQuestion": true
}`;
    }

    // Invoke the model with tool calling capability
    const response = await model.invoke(prompt, {
      configurable: { userId } // Pass userId for KB search tool
    });

    // Check if model made tool calls
    let toolCallResults = '';
    if (response.tool_calls && response.tool_calls.length > 0) {
      console.log('Tool calls made:', response.tool_calls.length);
      
      // Execute each tool call
      for (const toolCall of response.tool_calls) {
        if (toolCall.name === 'search_knowledge_base') {
          try {
            const result = await KB_SEARCH_TOOL.invoke(toolCall.args, {
              configurable: { userId }
            });
            toolCallResults += `\n${result}\n`;
          } catch (err) {
            console.error('Tool call error:', err);
            toolCallResults += `\nError searching knowledge base: ${err.message}\n`;
          }
        }
      }

      // If tools were called, invoke model again with tool results
      if (toolCallResults) {
        const followUpPrompt = `${prompt}

Tool search results:
${toolCallResults}

Based on the tool results above, now provide your response with the fills and message.`;
        
        const finalResponse = await model.invoke(followUpPrompt);

        let parsed = {};
        try {
          parsed = parseModelJson(finalResponse.content);
        } catch (parseError) {
          console.error('Filler Chat (tool follow-up) JSON parsing error:', parseError);
          parsed = {};
        }

        const fills = normalizeFills(parsed.fills, 'kb');

        if (input && input.trim()) {
          session.history.push({ role: 'user', content: input });
        }
        session.history.push({ role: 'assistant', content: parsed.message || '' });
        if (session.history.length > 20) session.history = session.history.slice(-20);

        return res.json({
          message: parsed.message || "Let's continue filling out the form.",
          fills,
          source: Object.keys(fills).length > 0 ? 'kb' : 'user',
          nextQuestion: parsed.nextQuestion !== false,
        });
      }
    }

    // No tool calls, parse direct response
    let parsed = {};
    try {
      parsed = parseModelJson(response.content);
    } catch (parseError) {
      console.error('Filler Chat JSON parsing error:', parseError);
      parsed = {};
    }

    const fills = normalizeFills(parsed.fills, 'user');

    if (input && input.trim()) {
      session.history.push({ role: 'user', content: input });
    }
    session.history.push({ role: 'assistant', content: parsed.message || '' });
    if (session.history.length > 20) session.history = session.history.slice(-20);

    res.json({
      message: parsed.message || "Let's continue filling out the form.",
      fills,
      source: Object.keys(fills).length > 0 ? 'kb' : 'user',
      nextQuestion: parsed.nextQuestion !== false,
    });
  } catch (error) {
    console.error('Filler Chat Error:', error);
    res.status(500).json({ error: error.message });
  }
};

const fillerChatWithDocument = async (req, res) => {
  try {
    const { sessionId, input, formStructure, currentSectionIndex, activeField, currentFormData, primaryData } = req.body;
    const file = req.file;
    const userId = req.user.id;

    if (!file) return res.status(400).json({ error: 'No document uploaded' });

    let docText = '';
    let docImages = [];
    try {
      const extracted = await extractTextFromFile(file.buffer, file.mimetype, file.originalname);
      docText = extracted.text || '';
      docImages = extracted.images || [];
      if (docText.length > 8000) docText = docText.slice(0, 8000) + '\n[Document truncated]';
    } catch (err) {
      console.error('Document extraction error:', err);
      return res.status(422).json({ error: 'Could not extract text from the uploaded document or image.' });
    }

    let session = sessions.get(sessionId);
    if (!session) {
      session = { userId, history: [] };
      sessions.set(sessionId, session);
    }

    let parsedFormStructure = formStructure;
    if (typeof formStructure === 'string') {
      try { parsedFormStructure = JSON.parse(formStructure); } catch (_) { parsedFormStructure = null; }
    }
    let parsedActiveField = activeField;
    if (typeof activeField === 'string') {
      try { parsedActiveField = JSON.parse(activeField); } catch (_) { parsedActiveField = null; }
    }
    let parsedCurrentFormData = currentFormData;
    if (typeof currentFormData === 'string') {
      try { parsedCurrentFormData = JSON.parse(currentFormData); } catch (_) { parsedCurrentFormData = {}; }
    }
    let parsedPrimaryData = primaryData;
    if (typeof primaryData === 'string') {
      try { parsedPrimaryData = JSON.parse(primaryData); } catch (_) { parsedPrimaryData = null; }
    }

    const sections = parsedFormStructure?.sections || parsedFormStructure?.Sections || [];
    const allSectionFields = sections.map((s, i) => ({
      section: s.title || `Section ${i + 1}`,
      fields: (s.fields || s.Fields || []).map((f) => ({
        id: f.id || f.label,
        label: f.label,
        type: f.type,
        required: f.required,
        options: f.options,
      }))
    }));

    // Identify unfilled fields
    const unfilledFields = [];
    allSectionFields.forEach(section => {
      section.fields.forEach(field => {
        const currentValue = parsedCurrentFormData?.[field.id];
        if (!currentValue || currentValue.toString().trim() === '') {
          unfilledFields.push({ ...field, section: section.section });
        }
      });
    });

    // Build primary data context
    const primaryDataContext = parsedPrimaryData ? `
PRIMARY USER DATA (Use this as the FIRST source of information):
${JSON.stringify(parsedPrimaryData, null, 2)}

IMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above before searching the knowledge base or document.
` : '';

    // Skip Milvus search for standalone images
    let kbContext = '';
    const isStandaloneImage = file.mimetype.startsWith('image/');
    if (!isStandaloneImage) {
      try {
        const kbResults = await searchMilvus(docText.slice(0, 500), userId, 5);
        kbContext = kbResults.length > 0
          ? `\nKnowledge Base:\n${kbResults.map((k) => k.content).join('\n')}`
          : '';
      } catch (err) {
        console.error('Milvus search error (non-fatal):', err.message);
        // Continue without KB context
      }
    }

    const history = session.history.map((m) => `${m.role === 'user' ? 'User' : 'Assistant'}: ${m.content}`).join('\n');
    const userMessage = input || `Please fill the form fields from this document.`;

    const imageDescriptions = docImages.length > 0
      ? `\n--- ATTACHED IMAGES: ---
We have extracted ${docImages.length} image(s) from the document: ${docImages.map(img => img.name).join(', ')}.
These image(s) are attached to this message and are visible to you. Please analyze them to help fill the form fields.
--- END ---`
      : '';

    const prompt = `You are a friendly AI assistant helping a user fill out a form from an uploaded document.
${primaryDataContext}
${kbContext}
${history ? `\nConversation so far:\n${history}\n` : ''}

--- DOCUMENT TEXT CONTENT ---
${docText}
--- END ---
${imageDescriptions}

All form fields grouped by section:
${JSON.stringify(allSectionFields)}

Unfilled fields (${unfilledFields.length} remaining):
${JSON.stringify(unfilledFields)}

User message: "${userMessage}"

Instructions:
- FIRST PRIORITY: Fill fields from PRIMARY USER DATA if available.
- SECOND PRIORITY: Extract values from the document text or attached images.
- THIRD PRIORITY: Use knowledge base if relevant.
- Acknowledge what you filled naturally and ask about remaining unfilled fields conversationally.
- For each field, set source to 'primary' if from PRIMARY USER DATA, 'document' if from the document text or attached images, or 'kb' if from knowledge base.
- Return ONLY a JSON object with:
  1. "message": your acknowledgment + next question about remaining fields
  2. "fills": object where keys are EXACT field IDs and values are { "value": "...", "source": "primary"|"document"|"kb" }
  3. "nextQuestion": true if more fields remain, false if complete

Example:
{
  "message": "I found your name in your profile and your email in the document! Now, what's your phone number?",
  "fills": {
    "Full Name": { "value": "Jane Doe", "source": "primary" },
    "Email": { "value": "john@example.com", "source": "document" }
  },
  "nextQuestion": true
}`;

    const model = getModel();
    
    // Build message content - include image if present
    let response;
    if (docImages.length > 0) {
      // Create multimodal content
      const contentParts = [
        { type: 'text', text: prompt }
      ];
      
      docImages.forEach(img => {
        contentParts.push({
          type: 'image_url',
          image_url: {
            url: `data:${img.mimetype};base64,${img.base64}`
          }
        });
      });

      const humanMessageContent = new HumanMessage({ content: contentParts });
      response = await model.invoke([humanMessageContent]);
    } else {
      // For text documents, use standard format
      response = await model.invoke(prompt);
    }
    
    let parsed = {};
    try {
      parsed = parseModelJson(response.content);
    } catch (parseError) {
      console.error('Filler Chat With Document JSON parsing error:', parseError);
      parsed = {};
    }

    const fills = normalizeFills(parsed.fills, 'document');

    session.history.push({ role: 'user', content: `[Uploaded ${file.originalname}] ${userMessage}` });
    session.history.push({ role: 'assistant', content: parsed.message || '' });
    if (session.history.length > 20) session.history = session.history.slice(-20);

    res.json({
      message: parsed.message || `Extracted ${Object.keys(fills).length} field(s) from the document.`,
      fills,
      source: 'document',
      nextQuestion: parsed.nextQuestion !== false,
    });
  } catch (error) {
    console.error('Filler Chat With Document Error:', error);
    res.status(500).json({ error: error.message });
  }
};

module.exports = {
  startIngestion,
  clarify,
  generateOutline,
  generateForm,
  autoFill,
  chat,
  chatWithDocument,
  suggestField,
  fillerChat,
  fillerChatWithDocument,
};

