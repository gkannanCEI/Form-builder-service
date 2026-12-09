package com.formbuilder.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.ai.AiSessionStore.Message;
import com.formbuilder.ai.AiSessionStore.Session;
import com.formbuilder.ai.ChatModelClient.ChatRequest;
import com.formbuilder.ai.ChatModelClient.ChatResult;
import com.formbuilder.ai.ChatModelClient.ImagePart;
import com.formbuilder.ai.ChatModelClient.ToolCall;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.service.DocumentTextExtractor;
import com.formbuilder.service.FormGenerationService;
import com.formbuilder.service.FormGenerationService.AssistantResponse;
import com.formbuilder.service.FormGenerationService.DocImage;
import com.formbuilder.service.FormGenerationService.GenerateParams;
import com.formbuilder.service.FormGenerationService.NormalizedForm;
import com.formbuilder.service.FormStructureSyncService;
import com.formbuilder.vector.VectorStore;
import com.formbuilder.vector.VectorStore.SearchHit;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * AI endpoints logic (controllers/aiController.js): guided form creation wizard, auto-fill, the form
 * builder chat (with intent routing chat / build_form / edit_form and a tool-calling fallback), field
 * suggestions and the Form Filler copilot (text, knowledge base and document). The chat model is
 * reached through {@link ChatModelClient}; knowledge base retrieval through {@link VectorStore}.
 * Conversation state is kept in the (stateful, in-memory) {@link AiSessionStore}.
 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final double DEFAULT_TEMPERATURE = 0.7;
    private static final int DOC_TEXT_LIMIT = 8000;

    /** An HTTP-level failure with its status; the message is returned as <code>{ error }</code>. */
    public static class AiException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        public AiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }

    /** An uploaded document (multer memory-storage file). */
    public record Upload(byte[] data, String mimetype, String name) {
        public Upload {
            if (data == null) data = new byte[0];
            if (mimetype == null) mimetype = "";
            if (name == null) name = "";
        }
    }

    /** Text and images extracted from an uploaded document. */
    public record Extracted(String text, List<DocImage> images) {
    }

    private final ChatModelClient chatClient;
    private final VectorStore vectorStore;
    private final FormGenerationService formGenerationService;
    private final DocumentTextExtractor documentTextExtractor;
    private final AiSessionStore sessions;
    private final FormRepository formRepository;
    private final FormStructureSyncService structureSyncService;
    private final ObjectMapper objectMapper;

    public AiService(ChatModelClient chatClient, VectorStore vectorStore, FormGenerationService formGenerationService,
                     DocumentTextExtractor documentTextExtractor, AiSessionStore sessions,
                     FormRepository formRepository, FormStructureSyncService structureSyncService,
                     ObjectMapper objectMapper) {
        this.chatClient = chatClient;
        this.vectorStore = vectorStore;
        this.formGenerationService = formGenerationService;
        this.documentTextExtractor = documentTextExtractor;
        this.sessions = sessions;
        this.formRepository = formRepository;
        this.structureSyncService = structureSyncService;
        this.objectMapper = objectMapper;
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Form creation wizard: start → clarify → outline → generate
    // ═════════════════════════════════════════════════════════════════════════════

    /** POST /start */
    public Map<String, Object> startIngestion(Long userId, JsonNode body) {
        String input = text(body, "input");
        String sessionId = String.valueOf(System.currentTimeMillis());
        while (sessions.find(sessionId).isPresent()) {
            sessionId = String.valueOf(Long.parseLong(sessionId) + 1);
        }

        List<SearchHit> relevant = vectorStore.search(input == null ? "" : input, userId, 5);
        String knowledgeContext = relevant.isEmpty() ? ""
                : "Relevant information from your knowledge base:\n"
                + relevant.stream().map(k -> "- " + k.content()).collect(Collectors.joining("\n")) + "\n\n";

        String systemPrompt = lines(
                "You are an AI Form Assistant. Your goal is to help the user create a comprehensive form.",
                knowledgeContext + "Based on the user's input: \"" + input + "\", analyze the requirements and ask 2-3 clarifying questions to understand the required sections and fields better. ",
                "Incorporate any relevant details from the knowledge base provided above if they apply to the form being created.");

        String reply = model(systemPrompt, null, DEFAULT_TEMPERATURE);

        Session session = sessions.create(sessionId, userId);
        session.add("system", systemPrompt);
        session.add("assistant", reply);
        session.setPhase("clarification");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("sessionId", sessionId);
        res.put("message", reply);
        res.put("phase", "clarification");
        return res;
    }

    /** POST /clarify */
    public Map<String, Object> clarify(Long userId, JsonNode body) {
        Session session = requireSession(text(body, "sessionId"), userId);
        String input = text(body, "input");

        String conversation = wizardHistory(session);
        String fullPrompt = conversation + "\n\nUser: " + input
                + "\n\nProvide a helpful response to continue the form creation process.";
        String reply = model(fullPrompt, null, DEFAULT_TEMPERATURE);

        session.add("user", input);
        session.add("assistant", reply);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", reply);
        res.put("phase", "clarification");
        return res;
    }

    /** POST /outline */
    public Map<String, Object> generateOutline(Long userId, JsonNode body) {
        Session session = requireSession(text(body, "sessionId"), userId);
        String conversation = wizardHistory(session);

        String prompt = lines(
                "Based on the following conversation, propose a high-level outline for a form.",
                "",
                "Conversation:",
                conversation,
                "",
                "GROUPING RULES (follow strictly):",
                "1. Propose sections that group related questions by theme (e.g. \"Personal Information\", \"Contact Details\") — never propose a section for a single unrelated question.",
                "2. Avoid empty or duplicate sections — do not repeat the same theme twice under different wording.",
                "3. For vague or short conversations, infer a standard, sensible outline for the type of form being requested.",
                "",
                "Return ONLY a valid JSON object with this exact structure, and nothing else:",
                "{",
                "  \"title\": \"Form Title\",",
                "  \"description\": \"Brief description of the form\",",
                "  \"sections\": [",
                "    { \"title\": \"Section Title\", \"purpose\": \"Brief purpose of this section\" }",
                "  ]",
                "}");

        String response = model(prompt, null, 0.3);

        JsonNode parsed;
        try {
            parsed = formGenerationService.parseModelJson(response);
        } catch (IllegalArgumentException e) {
            log.error("AI Outline JSON parsing error: {}", e.getMessage());
            throw new IllegalStateException("AI failed to generate a valid outline.");
        }

        ObjectNode outline = NF.objectNode();
        JsonNode t = parsed.path("title");
        outline.put("title", t.isTextual() && !t.textValue().isBlank() ? t.textValue().strip() : "Untitled Form");
        JsonNode d = parsed.path("description");
        outline.put("description", d.isTextual() ? d.textValue().strip() : "");
        ArrayNode sections = outline.putArray("sections");
        Set<String> seen = new HashSet<>();
        JsonNode rawSections = parsed.path("sections");
        if (rawSections.isArray()) {
            for (JsonNode s : rawSections) {
                JsonNode title = s.path("title");
                if (!title.isTextual() || title.textValue().isBlank()) continue;
                String key = title.textValue().strip().toLowerCase(Locale.ROOT);
                if (!seen.add(key)) continue;
                ObjectNode so = sections.addObject();
                so.put("title", title.textValue().strip());
                JsonNode purpose = s.path("purpose");
                so.put("purpose", purpose.isTextual() ? purpose.textValue().strip() : "");
            }
        }
        if (sections.isEmpty()) {
            ObjectNode so = sections.addObject();
            so.put("title", "General Information");
            so.put("purpose", "General questions for this form.");
        }

        session.setOutline(outline);
        session.setPhase("outline");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("outline", outline);
        res.put("phase", "outline");
        return res;
    }

    /** POST /generate */
    public Map<String, Object> generateForm(Long userId, JsonNode body) {
        String sessionId = text(body, "sessionId");
        Session session = requireSession(sessionId, userId);
        String conversation = wizardHistory(session);

        JsonNode approved = body == null ? null : body.get("approvedOutline");
        JsonNode outline = truthy(approved) ? approved : session.getOutline();
        String outlineJson = outline == null ? "undefined" : compact(outline);

        String prompt = lines(
                "Based on the conversation and the approved outline below, generate the full form structure in JSON format.",
                "",
                "Approved Outline:",
                outlineJson,
                "",
                "Conversation History:",
                conversation,
                "",
                "CRITICAL GROUPING RULES (follow strictly — these determine form quality):",
                "1. Group related questions into the SAME section by theme. Never create a section for a single unrelated question.",
                "2. Avoid empty or duplicate sections — never repeat the same section theme twice under different wording.",
                "3. Ensure every section contains at least one meaningful field.",
                "4. Preserve the order and intent of the approved outline above.",
                "",
                "The output must be a valid JSON object with the following structure:",
                "{",
                "  \"title\": \"Form Title\",",
                "  \"description\": \"Form Description\",",
                "  \"sections\": [",
                "    {",
                "      \"title\": \"Section Title\",",
                "      \"fields\": [",
                "        {",
                "          \"label\": \"Field Label\",",
                "          \"type\": \"" + String.join("|", FormGenerationService.FIELD_TYPES) + "\",",
                "          \"required\": true/false,",
                "          \"options\": [] (only for select/checkbox)",
                "        }",
                "      ]",
                "    }",
                "  ]",
                "}",
                "",
                "Return ONLY the JSON.");

        String response = model(prompt, null, 0.2);

        JsonNode raw;
        try {
            raw = formGenerationService.parseModelJson(response);
        } catch (IllegalArgumentException e) {
            log.error("AI JSON parsing error: {}", e.getMessage());
            throw new IllegalStateException("AI failed to generate a valid form structure.");
        }

        NormalizedForm normalized = formGenerationService.normalizeGeneratedForm(raw);
        if (normalized.sections().isEmpty()) {
            throw new IllegalStateException("AI failed to generate a valid form structure with at least one section.");
        }

        String title = normalized.title().isEmpty() ? "Untitled Form" : normalized.title();
        Map<String, Object> structure = new LinkedHashMap<>();
        List<Object> sectionMaps = new ArrayList<>();
        for (FormGenerationService.NormalizedSection s : normalized.sections()) {
            List<Object> fieldMaps = new ArrayList<>();
            for (FormGenerationService.NormalizedField f : s.fields()) {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("label", f.label());
                fm.put("type", f.type());
                fm.put("required", f.required());
                fm.put("isSupplement", f.isSupplement());
                fm.put("options", new ArrayList<>(f.options()));
                fieldMaps.add(fm);
            }
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("title", s.title());
            sm.put("fields", fieldMaps);
            sectionMaps.add(sm);
        }
        structure.put("sections", sectionMaps);

        Form form = new Form();
        form.setTitle(title);
        form.setDescription(normalized.description());
        form.setStructure(structure);
        form.setValidationRules(new ArrayList<>());
        form.setOverrideCodes(new ArrayList<>());
        form.setCreatorId(session.getUserId());
        form = formRepository.save(form);

        FormStructureSyncService.SyncedResult synced = structureSyncService.syncFormStructure(form.getId(), structure,
                new ArrayList<>(), title);
        form.setStructure(synced.structure());
        form = formRepository.save(form);

        sessions.remove(sessionId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("formId", form.getId());
        res.put("structure", synced.structure());
        return res;
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Auto-fill and field suggestion
    // ═════════════════════════════════════════════════════════════════════════════

    /** POST /fill */
    public Map<String, Object> autoFill(Long userId, JsonNode body) {
        JsonNode formStructure = body == null ? null : body.get("formStructure");
        String contextText = text(body, "contextText");

        ArrayNode fields = flattenFields(formStructure);
        ArrayNode labels = NF.arrayNode();
        fields.forEach(f -> labels.add(f.has("label") ? f.get("label") : NullNode.getInstance()));
        List<SearchHit> kbResults = vectorStore.search(compact(labels), userId, 10);
        String kbContext = kbResults.stream().map(SearchHit::content).collect(Collectors.joining("\n"));
        String docContext = contextText != null && !contextText.isEmpty() ? "\nDocument context: " + contextText : "";

        String prompt = lines(
                "You are an AI assistant helping to fill a form. ",
                "    Based on the context provided, extract the most likely values for each field. ",
                "    Also, identify the source for each value (either 'kb' for knowledge base or 'doc' for document context).",
                "    ",
                "    Knowledge Base Context:",
                "    " + kbContext,
                "    ",
                "    Document Context:",
                "    " + docContext,
                "    ",
                "    Fields:",
                "    " + compact(fields),
                "    ",
                "    Return a JSON object where keys are the EXACT field IDs provided in the 'Fields' array above, and values are objects containing 'value' and 'source'.",
                "    Example: { \"uuid-1234\": { \"value\": \"John Doe\", \"source\": \"kb\" } }",
                "    If a value is not found for a field ID, omit it from the object.",
                "    Return ONLY the JSON.");

        String response = model(prompt, null, DEFAULT_TEMPERATURE);

        JsonNode results;
        try {
            results = formGenerationService.parseModelJson(response);
        } catch (IllegalArgumentException e) {
            log.error("Auto-fill JSON parsing error: {}", e.getMessage());
            // Non-fatal: an unfilled form is still usable.
            results = NF.objectNode();
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("results", results);
        return res;
    }

    /** POST /suggest-field */
    public JsonNode suggestField(JsonNode body) {
        String fieldLabel = text(body, "fieldLabel");
        String prompt = lines(
                "You are an AI Form Builder assistant.",
                "    A user is adding a field with the label: \"" + fieldLabel + "\".",
                "    Suggest the most appropriate field type and validation rules (regex pattern, min, max) for this field.",
                "",
                "    Available field types: " + String.join(", ", FormGenerationService.FIELD_TYPES),
                "",
                "    Return a JSON object with the following structure:",
                "    {",
                "      \"type\": \"suggested type\",",
                "      \"validation\": {",
                "        \"regex\": \"regex pattern if applicable\",",
                "        \"message\": \"error message if validation fails\",",
                "        \"min\": number or null,",
                "        \"max\": number or null",
                "      },",
                "      \"reasoning\": \"brief explanation of why these were suggested\"",
                "    }",
                "",
                "    Return ONLY the JSON.");

        String response = model(prompt, null, DEFAULT_TEMPERATURE);

        JsonNode parsed;
        try {
            parsed = formGenerationService.parseModelJson(response);
        } catch (IllegalArgumentException e) {
            log.error("Field suggestion JSON parsing error: {}", e.getMessage());
            throw new IllegalStateException("AI failed to generate a valid field suggestion.");
        }
        ObjectNode suggestions = parsed.isObject() ? (ObjectNode) parsed : NF.objectNode();
        JsonNode type = suggestions.get("type");
        if (type == null || !type.isTextual() || !FormGenerationService.FIELD_TYPES.contains(type.textValue().strip())) {
            suggestions.put("type", "text");
        }
        return suggestions;
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Form builder chat
    // ═════════════════════════════════════════════════════════════════════════════

    /** POST /chat */
    public Map<String, Object> chat(Long userId, JsonNode body) {
        String sessionId = text(body, "sessionId");
        String input = text(body, "input");
        JsonNode currentField = body == null ? null : body.get("currentField");
        JsonNode formContext = body == null ? null : body.get("formContext");
        String defaultSectionIndex = sectionIndexNumber(body == null ? null : body.get("currentSectionIndex"));

        Session session = sessions.getOrCreate(sessionId, userId);

        String fieldInfo = truthy(currentField)
                ? "\nFocused field: \"" + jsText(currentField, "label") + "\" (" + jsText(currentField, "type") + ")."
                : "";
        List<SearchHit> kbResults = vectorStore.search(input == null ? "" : input, session.getUserId(), 3);
        String kbContext = kbResults.isEmpty() ? ""
                : "\nKnowledge base context:\n" + kbResults.stream().map(SearchHit::content).collect(Collectors.joining("\n"));
        String history = historyText(session);

        String formTitle = orDefault(formContext == null ? null : formContext.get("title"), "Untitled");
        JsonNode sections = formContext == null ? null : formContext.get("sections");
        String structureSummary = structureSummary(sections, "No sections yet.");
        String processRules = listSummary(formContext, "validationRules", "\nExisting process-level rules:\n");
        String overrideCodes = listSummary(formContext, "overrideCodes", "\nExisting override codes:\n");

        String systemPrompt = lines(
                "You are an AI Form Builder assistant. Use the provided tools to modify the form based on the user's request.",
                "",
                "Form title: \"" + formTitle + "\"",
                "Active section index: " + defaultSectionIndex,
                fieldInfo,
                "Full form structure (all sections and fields):",
                structureSummary,
                processRules + overrideCodes,
                kbContext,
                history.isEmpty() ? "" : "\nConversation so far:\n" + history,
                "",
                "Rules:",
                "- Default sectionIndex is " + defaultSectionIndex + " unless the user specifies another section.",
                "- fieldId must always be the exact field label as shown in the form structure above (e.g. \"Full Name\") — never a UUID.",
                "- For select/radio/checkbox fields, always include an options array.",
                "- You may call multiple tools in one turn.",
                "- After calling tools, reply with a brief natural-language confirmation.",
                "- Use add_field to add a new field, remove_field to delete a field.",
                "- Use add_section to add a new section, remove_section to delete a section (cannot remove the last section).",
                "- When adding sections, group related fields into the SAME section by theme — never create a new section for a single question/field unless it is genuinely unrelated to every existing section.",
                "- Use set_field_validation to add constraints (min/max length, numeric range, date range, regex) to a specific field.",
                "- Use add_process_rule to add a submission-gating rule (runs at final submit). Use severity \"error\" to hard-block or \"warning\" to allow manager override.",
                "- Use add_page_rule to add a cross-field check that must pass before the user can advance to the next section.",
                "- Use add_override_code to register a manager code that satisfies a specific warning-severity process rule.",
                "- If the user asks to add or mark a question as supplemental, a supplement field, or \"in supplement field part\" / \"under supplement section\" / \"as supplementary question\", make sure to set the isSupplement property to true on the add_field or update_field tool call.");

        // Centralized intent classification + structured generation. Only "edit_form" falls through to
        // the incremental tool-calling flow below.
        try {
            AssistantResponse result = formGenerationService.generateAssistantResponse(new GenerateParams(
                    invoker(0.2), "text", input == null ? "undefined" : input, List.of(), "", formTitle,
                    arrayOrEmpty(sections), kbContext, history));

            if (!"edit_form".equals(result.intent())) {
                session.add("user", input);
                session.add("assistant", result.reply());
                session.trimTo(10);

                Map<String, Object> res = new LinkedHashMap<>();
                res.put("message", result.reply());
                res.put("actions", result.actions());
                res.put("source", "build_form".equals(result.intent()) ? (!kbResults.isEmpty() ? "kb" : "ai") : "chat");
                return res;
            }
        } catch (Exception classificationError) {
            log.error("[AI Chat] Intent classification/generation failed, falling back to tool-calling flow: {}",
                    classificationError.getMessage());
        }

        ChatResult response = chatClient.chat(new ChatRequest(systemPrompt, input, List.of(), FormTools.ALL_FORM_TOOLS,
                DEFAULT_TEMPERATURE));
        List<ObjectNode> actions = FormTools.executeToolCalls(response.toolCalls());

        String content = response.content().strip();
        String message = !content.isEmpty() ? content
                : !actions.isEmpty() ? "Done — applied " + actions.size() + " change(s) to your form."
                : "How can I help with your form?";

        session.add("user", input);
        session.add("assistant", message);
        session.trimTo(10);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        res.put("actions", actions);
        res.put("source", !kbResults.isEmpty() ? "kb" : "ai");
        return res;
    }

    /** POST /chat-with-doc (multipart: document + string fields). */
    public Map<String, Object> chatWithDocument(Long userId, Map<String, String> params, Upload file) {
        if (file == null) {
            throw new AiException(400, "No document uploaded");
        }
        String sessionId = params.get("sessionId");
        String input = params.get("input");

        Extracted extracted;
        String docText;
        List<DocImage> docImages;
        try {
            extracted = extractTextFromFile(file);
            docText = extracted.text() == null ? "" : extracted.text();
            docImages = extracted.images();
            if (docText.length() > DOC_TEXT_LIMIT) {
                docText = docText.substring(0, DOC_TEXT_LIMIT) + "\n[Document truncated for length]";
            }
        } catch (Exception extractErr) {
            log.error("Document extraction error: {}", extractErr.getMessage());
            throw new AiException(422, "Could not extract text from the uploaded document.");
        }

        Session session = sessions.getOrCreate(sessionId, userId);
        String defaultSectionIndex = parseIntString(params.get("currentSectionIndex"));
        JsonNode formContext = parseJsonOrNull(params.get("formContext"));
        JsonNode currentField = parseJsonOrNull(params.get("currentField"));

        String fieldInfo = truthy(currentField)
                ? "\nFocused field: \"" + jsText(currentField, "label") + "\" (" + jsText(currentField, "type") + ")."
                : "";

        String kbContext = "";
        boolean standaloneImage = file.mimetype().startsWith("image/");
        if (!standaloneImage) {
            try {
                String q = input != null && !input.isEmpty() ? input : docText.substring(0, Math.min(500, docText.length()));
                List<SearchHit> kbResults = vectorStore.search(q, session.getUserId(), 3);
                kbContext = kbResults.isEmpty() ? ""
                        : "\nKnowledge base:\n" + kbResults.stream().map(SearchHit::content).collect(Collectors.joining("\n"));
            } catch (Exception err) {
                log.error("Vector search error (non-fatal): {}", err.getMessage());
            }
        }

        String history = historyText(session);
        String formTitle = orDefault(formContext == null ? null : formContext.get("title"), "Untitled");
        JsonNode sections = formContext == null ? null : formContext.get("sections");
        String structureSummary = structureSummary(sections, "No sections yet");
        String processRules = listSummary(formContext, "validationRules", "\nExisting process-level rules:\n");
        String userMessage = input != null && !input.isEmpty() ? input : "Please analyse this document and help me with my form.";
        String uploadedLabel = "[Uploaded: " + file.name() + "] " + userMessage;

        try {
            AssistantResponse result = formGenerationService.generateAssistantResponse(new GenerateParams(
                    invoker(0.2), "document", userMessage, docImages, docText, formTitle, arrayOrEmpty(sections),
                    kbContext, history));

            if (!"edit_form".equals(result.intent())) {
                session.add("user", uploadedLabel);
                session.add("assistant", result.reply());
                session.trimTo(10);

                Map<String, Object> res = new LinkedHashMap<>();
                res.put("message", result.reply());
                res.put("actions", result.actions());
                res.put("source", "build_form".equals(result.intent()) ? "document" : "chat");
                return res;
            }
        } catch (Exception classificationError) {
            log.error("[AI Doc Chat] Intent classification/generation failed, falling back to tool-calling flow: {}",
                    classificationError.getMessage());
        }

        String imageDescriptions = !docImages.isEmpty()
                ? "\n--- ATTACHED IMAGES: ---\nWe have extracted " + docImages.size() + " image(s) from the document: "
                + docImages.stream().map(DocImage::name).collect(Collectors.joining(", "))
                + ".\nThese image(s) are attached to this message and are visible to you. Please analyze them for form structures, mockup designs, layout, or field data.\n--- END ---"
                : "";

        boolean htmlDoc = docText.contains("<form") || docText.contains("<input") || docText.contains("<select")
                || docText.contains("<textarea");

        String systemPrompt = lines(
                "You are an AI Form Builder assistant. The user has uploaded a document: \"" + file.name() + "\".",
                "",
                "Form title: \"" + formTitle + "\"",
                "Active section index: " + defaultSectionIndex,
                fieldInfo,
                "Full form structure (all sections and fields):",
                structureSummary,
                processRules,
                kbContext,
                history.isEmpty() ? "" : "\nConversation so far:\n" + history,
                "",
                "--- DOCUMENT TEXT CONTENT ---",
                docText,
                "--- END ---",
                imageDescriptions,
                "",
                "Instructions:",
                "- If the form already has fields, use update_field (with a \"value\" argument) to fill them from the document text or attached images.",
                "- If the form has no fields yet, use add_section and add_field to build the form structure from the document structure and design.",
                "- Group related fields into the SAME section by theme (e.g. \"Full Name\", \"Date of Birth\" -> \"Personal Information\"; \"Email\", \"Phone\" -> \"Contact Details\"). NEVER create a new section for a single field — a section must contain at least 2 related fields unless the document truly has only one field overall. Do not create duplicate sections for the same theme.",
                docImages.size() > 1
                        ? "- Multiple images (" + docImages.size() + ") were extracted from this document: treat EACH image as EXACTLY ONE section, in order, using a title inferred from that image's content. Extract every field visible in an image into that image's own section — never merge two images into one section or split one image's fields across sections."
                        : "",
                htmlDoc ? "- For HTML documents: Extract form structure from HTML tags (form, input, select, textarea, label, etc.) and create corresponding fields." : "",
                "- Use remove_field to delete a field, remove_section to delete a section (cannot remove the last section).",
                "- Default sectionIndex is " + defaultSectionIndex + ".",
                "- fieldId must be the exact field label as shown in the form structure above — never a UUID.",
                "- If the document structure, attached images, or user indicates that certain fields/questions are supplemental, supplementary, or are under a \"Supplement Section\" / \"Supplement Part\" / \"Supplement Field Part\" / \"Supplement questions\", make sure to set the isSupplement property to true on the add_field or update_field tool call.",
                "- You may call multiple tools in one turn.",
                "- Use set_field_validation to add constraints to a field (min/max length, numeric range, date range, regex).",
                "- Use add_process_rule to add a submission-gating rule with severity \"error\" (hard block) or \"warning\" (overridable).",
                "- Use add_page_rule to add a cross-field check enforced before advancing to the next section.",
                "- After calling tools, reply with a brief confirmation.");

        ChatResult response;
        if (!docImages.isEmpty()) {
            // Multimodal: a single human message with text followed by the images.
            response = chatClient.chat(new ChatRequest(null, systemPrompt + "\n\n" + userMessage, toImageParts(docImages),
                    FormTools.ALL_FORM_TOOLS, DEFAULT_TEMPERATURE));
        } else {
            response = chatClient.chat(new ChatRequest(systemPrompt, userMessage, List.of(), FormTools.ALL_FORM_TOOLS,
                    DEFAULT_TEMPERATURE));
        }

        List<ObjectNode> actions = FormTools.executeToolCalls(response.toolCalls());
        String content = response.content().strip();
        String message = !content.isEmpty() ? content
                : !actions.isEmpty() ? "Applied " + actions.size() + " change(s) from \"" + file.name() + "\"."
                : "Document processed.";

        session.add("user", uploadedLabel);
        session.add("assistant", message);
        session.trimTo(10);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        res.put("actions", actions);
        res.put("source", "document");
        return res;
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Form Filler copilot
    // ═════════════════════════════════════════════════════════════════════════════

    /** POST /filler-chat */
    public Map<String, Object> fillerChat(Long userId, JsonNode body) {
        String sessionId = text(body, "sessionId");
        String input = text(body, "input");
        JsonNode formStructure = body == null ? null : body.get("formStructure");
        JsonNode currentFormData = body == null ? null : body.get("currentFormData");
        JsonNode primaryData = body == null ? null : body.get("primaryData");
        boolean usePrimaryData = truthy(body == null ? null : body.get("usePrimaryData"));
        boolean useKnowledgeBase = truthy(body == null ? null : body.get("useKnowledgeBase"));

        Session session = sessions.getOrCreate(sessionId, userId);

        ArrayNode allSectionFields = buildSectionFields(formStructure);
        ArrayNode unfilled = buildUnfilledFields(allSectionFields, currentFormData);
        String history = historyText(session);
        boolean initialGreeting = input == null || input.isBlank();

        String primaryDataContext = usePrimaryData && truthy(primaryData)
                ? "\nPRIMARY USER DATA (Use this as the FIRST source of information):\n" + pretty(primaryData)
                + "\n\nIMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above.\n"
                : "";

        List<ChatModelClient.ToolSpec> tools = useKnowledgeBase ? List.of(FormTools.KB_SEARCH_TOOL) : List.of();

        String prompt;
        if (initialGreeting) {
            prompt = lines(
                    "You are a friendly AI assistant helping a user fill out a form through natural conversation.",
                    "",
                    "All form fields grouped by section:",
                    compact(allSectionFields),
                    "",
                    "Unfilled fields (" + unfilled.size() + " total):",
                    compact(unfilled),
                    "",
                    "Instructions:",
                    "- This is the START of the conversation. Greet the user warmly and briefly.",
                    "- Tell them you're here to help fill out the form.",
                    "- Mention they can provide information by typing, or use the \"Fill from Profile & KB\" button for automatic filling.",
                    "- DO NOT fill any fields yet - just greet and wait for their input.",
                    "- Return a JSON object with:",
                    "  1. \"message\": your greeting message",
                    "  2. \"fills\": {} (empty object)",
                    "  3. \"nextQuestion\": true",
                    "",
                    "Example:",
                    "{",
                    "  \"message\": \"Hi! I'm here to help you fill out this form. You can answer the questions as we go, or click 'Fill from Profile & KB' to auto-fill from your saved information. What would you like to do?\",",
                    "  \"fills\": {},",
                    "  \"nextQuestion\": true",
                    "}");
        } else {
            StringBuilder instructions = new StringBuilder(
                    "- Extract values from the user's response for any fields you can identify.\n");
            if (usePrimaryData) {
                instructions.append("- FIRST PRIORITY: Check if any unfilled fields can be filled from PRIMARY USER DATA.\n");
            }
            if (useKnowledgeBase) {
                instructions.append("- SECOND PRIORITY: For remaining unfilled fields, use search_knowledge_base to look for information.\n");
            }
            instructions.append("- Acknowledge what you filled naturally.\n");
            instructions.append("- Then ask about the NEXT unfilled fields.\n");
            instructions.append("- If all fields are now filled, congratulate the user.\n");
            instructions.append("- For select/dropdown fields, mention the available options.\n");

            List<String> sources = new ArrayList<>();
            if (usePrimaryData) sources.add("\"primary\"");
            if (useKnowledgeBase) sources.add("\"kb\"");
            sources.add("\"user\"");
            instructions.append("- Use source: ").append(String.join(" for PRIMARY DATA, ", sources))
                    .append(" for user responses.\n");

            prompt = lines(
                    "You are a friendly AI assistant helping a user fill out a form through natural conversation.",
                    "",
                    primaryDataContext,
                    useKnowledgeBase ? "You have access to a tool called \"search_knowledge_base\" that lets you search the user's knowledge base for information." : "",
                    "",
                    history.isEmpty() ? "" : "Conversation so far:\n" + history + "\n",
                    "User's latest response: \"" + input + "\"",
                    "",
                    "All form fields grouped by section:",
                    compact(allSectionFields),
                    "",
                    "Unfilled fields (" + unfilled.size() + " remaining):",
                    compact(unfilled),
                    "",
                    "Instructions:",
                    instructions + "",
                    "- Return a JSON object with:",
                    "  1. \"message\": your acknowledgment + next question",
                    "  2. \"fills\": object where keys are EXACT field IDs and values are { \"value\": \"...\", \"source\": " + String.join("|", sources) + " }",
                    "  3. \"nextQuestion\": true if more fields remain, false if complete",
                    "",
                    "Example:",
                    "{",
                    "  \"message\": \"Got it! I've noted your name as John Doe. Now, what's your email address?\",",
                    "  \"fills\": {",
                    "    \"Full Name\": { \"value\": \"John Doe\", \"source\": \"user\" }",
                    "  },",
                    "  \"nextQuestion\": true",
                    "}");
        }

        ChatResult response = chatClient.chat(new ChatRequest(null, prompt, List.of(), tools, DEFAULT_TEMPERATURE));

        String toolCallResults = "";
        for (ToolCall toolCall : response.toolCalls()) {
            if (FormTools.KB_SEARCH_TOOL_NAME.equals(toolCall.name())) {
                toolCallResults += "\n" + FormTools.searchKnowledgeBase(vectorStore, toolCall.args(), userId) + "\n";
            }
        }

        if (!response.toolCalls().isEmpty() && !toolCallResults.isEmpty()) {
            String followUpPrompt = prompt + "\n\nTool search results:\n" + toolCallResults
                    + "\n\nBased on the tool results above, now provide your response with the fills and message.";
            ChatResult finalResponse = chatClient.chat(new ChatRequest(null, followUpPrompt, List.of(), tools,
                    DEFAULT_TEMPERATURE));
            return fillerResult(session, input, finalResponse.content(), "kb", null, true);
        }

        return fillerResult(session, input, response.content(), "user", null, false);
    }

    /** POST /filler-chat-with-doc (multipart: document + string fields). */
    public Map<String, Object> fillerChatWithDocument(Long userId, Map<String, String> params, Upload file) {
        if (file == null) {
            throw new AiException(400, "No document uploaded");
        }
        String sessionId = params.get("sessionId");
        String input = params.get("input");

        String docText;
        List<DocImage> docImages;
        try {
            Extracted extracted = extractTextFromFile(file);
            docText = extracted.text() == null ? "" : extracted.text();
            docImages = extracted.images();
            if (docText.length() > DOC_TEXT_LIMIT) docText = docText.substring(0, DOC_TEXT_LIMIT) + "\n[Document truncated]";
        } catch (Exception err) {
            log.error("Document extraction error: {}", err.getMessage());
            throw new AiException(422, "Could not extract text from the uploaded document or image.");
        }

        Session session = sessions.getOrCreate(sessionId, userId);

        JsonNode formStructure = parseJsonOrNull(params.get("formStructure"));
        JsonNode currentFormData = params.get("currentFormData") == null ? null
                : orEmptyObject(parseJsonOrNull(params.get("currentFormData")));
        JsonNode primaryData = parseJsonOrNull(params.get("primaryData"));

        ArrayNode allSectionFields = buildSectionFields(formStructure);
        ArrayNode unfilled = buildUnfilledFields(allSectionFields, currentFormData);

        String primaryDataContext = truthy(primaryData)
                ? "\nPRIMARY USER DATA (Use this as the FIRST source of information):\n" + pretty(primaryData)
                + "\n\nIMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above before searching the knowledge base or document.\n"
                : "";

        String kbContext = "";
        if (!file.mimetype().startsWith("image/")) {
            try {
                List<SearchHit> kbResults = vectorStore.search(docText.substring(0, Math.min(500, docText.length())), userId, 5);
                kbContext = kbResults.isEmpty() ? ""
                        : "\nKnowledge Base:\n" + kbResults.stream().map(SearchHit::content).collect(Collectors.joining("\n"));
            } catch (Exception err) {
                log.error("Vector search error (non-fatal): {}", err.getMessage());
            }
        }

        String history = historyText(session);
        String userMessage = input != null && !input.isEmpty() ? input : "Please fill the form fields from this document.";

        String imageDescriptions = !docImages.isEmpty()
                ? "\n--- ATTACHED IMAGES: ---\nWe have extracted " + docImages.size() + " image(s) from the document: "
                + docImages.stream().map(DocImage::name).collect(Collectors.joining(", "))
                + ".\nThese image(s) are attached to this message and are visible to you. Please analyze them to help fill the form fields.\n--- END ---"
                : "";

        String prompt = lines(
                "You are a friendly AI assistant helping a user fill out a form from an uploaded document.",
                primaryDataContext,
                kbContext,
                history.isEmpty() ? "" : "\nConversation so far:\n" + history + "\n",
                "",
                "--- DOCUMENT TEXT CONTENT ---",
                docText,
                "--- END ---",
                imageDescriptions,
                "",
                "All form fields grouped by section:",
                compact(allSectionFields),
                "",
                "Unfilled fields (" + unfilled.size() + " remaining):",
                compact(unfilled),
                "",
                "User message: \"" + userMessage + "\"",
                "",
                "Instructions:",
                "- FIRST PRIORITY: Fill fields from PRIMARY USER DATA if available.",
                "- SECOND PRIORITY: Extract values from the document text or attached images.",
                "- THIRD PRIORITY: Use knowledge base if relevant.",
                "- Acknowledge what you filled naturally and ask about remaining unfilled fields conversationally.",
                "- For each field, set source to 'primary' if from PRIMARY USER DATA, 'document' if from the document text or attached images, or 'kb' if from knowledge base.",
                "- Return ONLY a JSON object with:",
                "  1. \"message\": your acknowledgment + next question about remaining fields",
                "  2. \"fills\": object where keys are EXACT field IDs and values are { \"value\": \"...\", \"source\": \"primary\"|\"document\"|\"kb\" }",
                "  3. \"nextQuestion\": true if more fields remain, false if complete",
                "",
                "Example:",
                "{",
                "  \"message\": \"I found your name in your profile and your email in the document! Now, what's your phone number?\",",
                "  \"fills\": {",
                "    \"Full Name\": { \"value\": \"Jane Doe\", \"source\": \"primary\" },",
                "    \"Email\": { \"value\": \"[REDACTED_EMAIL]\", \"source\": \"document\" }",
                "  },",
                "  \"nextQuestion\": true",
                "}");

        ChatResult response = chatClient.chat(new ChatRequest(null, prompt, toImageParts(docImages), List.of(),
                DEFAULT_TEMPERATURE));

        JsonNode parsed = parseOrEmpty(response.content(), "Filler Chat With Document");
        ObjectNode fills = normalizeFills(parsed.get("fills"), "document");

        String messageText = jsString(parsed.get("message"));
        session.add("user", "[Uploaded " + file.name() + "] " + userMessage);
        session.add("assistant", messageText);
        session.trimTo(20);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", !messageText.isEmpty() ? messageText : "Extracted " + fills.size() + " field(s) from the document.");
        res.put("fills", fills);
        res.put("source", "document");
        res.put("nextQuestion", !isFalse(parsed.get("nextQuestion")));
        return res;
    }

    private Map<String, Object> fillerResult(Session session, String input, String content, String defaultSource,
                                             String unused, boolean followUp) {
        JsonNode parsed = parseOrEmpty(content, followUp ? "Filler Chat (tool follow-up)" : "Filler Chat");
        ObjectNode fills = normalizeFills(parsed.get("fills"), defaultSource);

        String messageText = jsString(parsed.get("message"));
        if (input != null && !input.isBlank()) {
            session.add("user", input);
        }
        session.add("assistant", messageText);
        session.trimTo(20);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", !messageText.isEmpty() ? messageText : "Let's continue filling out the form.");
        res.put("fills", fills);
        res.put("source", fills.size() > 0 ? "kb" : "user");
        res.put("nextQuestion", !isFalse(parsed.get("nextQuestion")));
        return res;
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Document extraction (extractTextFromFile)
    // ═════════════════════════════════════════════════════════════════════════════

    /** Extracts text (and embedded/standalone images) from an uploaded file. */
    public Extracted extractTextFromFile(Upload file) {
        String mimetype = file.mimetype();
        String name = file.name();
        byte[] data = file.data();

        if (mimetype.startsWith("image/")) {
            return new Extracted("[Image uploaded - will be analyzed by vision model]",
                    List.of(new DocImage(mimetype, java.util.Base64.getEncoder().encodeToString(data), name)));
        }
        if ("text/html".equals(mimetype) || name.endsWith(".html") || name.endsWith(".htm")) {
            return new Extracted(new String(data, StandardCharsets.UTF_8), List.of());
        }
        if ("application/pdf".equals(mimetype)) {
            return new Extracted(documentTextExtractor.extractPdfText(data), List.of());
        }
        String docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if ("application/msword".equals(mimetype) || docx.equals(mimetype)) {
            String text = documentTextExtractor.extractDocxText(data);
            List<DocImage> images = new ArrayList<>();
            if (docx.equals(mimetype)) {
                try {
                    for (DocumentTextExtractor.ExtractedImage img : documentTextExtractor.extractDocxImages(data)) {
                        if (Set.of("image/png", "image/jpeg", "image/gif", "image/bmp").contains(img.contentType())) {
                            images.add(new DocImage(img.contentType(),
                                    java.util.Base64.getEncoder().encodeToString(img.data()), img.fileName()));
                        }
                    }
                } catch (Exception e) {
                    log.error("Error extracting images from docx: {}", e.getMessage());
                }
            }
            return new Extracted(text, images);
        }
        return new Extracted(new String(data, StandardCharsets.UTF_8), List.of());
    }

    // ═════════════════════════════════════════════════════════════════════════════
    // Helpers
    // ═════════════════════════════════════════════════════════════════════════════

    private static String lines(String... l) {
        return String.join("\n", l);
    }

    /** Plain-text model call; returns the reply content. */
    private String model(String prompt, String system, double temperature) {
        return chatClient.chat(ChatRequest.text(system, prompt, temperature)).content();
    }

    /** Adapter used by FormGenerationService: a message content (text or text+image_url parts) → reply text. */
    private FormGenerationService.ModelInvoker invoker(double temperature) {
        return content -> {
            StringBuilder text = new StringBuilder();
            List<ImagePart> images = new ArrayList<>();
            if (content.isArray()) {
                for (JsonNode part : content) {
                    String type = part.path("type").asText("");
                    if ("text".equals(type)) {
                        text.append(part.path("text").asText(""));
                    } else if ("image_url".equals(type)) {
                        String url = part.path("image_url").path("url").asText("");
                        int marker = url.indexOf(";base64,");
                        if (url.startsWith("data:") && marker > 0) {
                            images.add(new ImagePart(url.substring(5, marker), url.substring(marker + 8)));
                        }
                    }
                }
            } else {
                text.append(content.asText());
            }
            return chatClient.chat(new ChatRequest(null, text.toString(), images, List.of(), temperature)).content();
        };
    }

    private static List<ImagePart> toImageParts(List<DocImage> images) {
        return images.stream().map(i -> new ImagePart(i.mimetype(), i.base64())).collect(Collectors.toList());
    }

    private Session requireSession(String sessionId, Long userId) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || !session.getUserId().equals(userId)) {
            throw new AiException(404, "Session not found");
        }
        return session;
    }

    private static String wizardHistory(Session session) {
        return session.history().stream()
                .map(m -> ("system".equals(m.role()) ? "System" : "user".equals(m.role()) ? "User" : "Assistant")
                        + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    private static String historyText(Session session) {
        return session.history().stream()
                .map((Message m) -> ("user".equals(m.role()) ? "User" : "Assistant") + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    private static String text(JsonNode body, String name) {
        if (body == null) return null;
        JsonNode n = body.get(name);
        if (n == null || n.isNull()) return null;
        return n.isTextual() ? n.textValue() : n.asText();
    }

    private static String jsText(JsonNode node, String name) {
        JsonNode n = node == null ? null : node.get(name);
        if (n == null) return "undefined";
        if (n.isNull()) return "null";
        return n.isValueNode() ? n.asText() : n.toString();
    }

    private static String jsString(JsonNode n) {
        if (!truthy(n)) return "";
        return n.isValueNode() ? n.asText() : n.toString();
    }

    private static boolean isFalse(JsonNode n) {
        return n != null && n.isBoolean() && !n.booleanValue();
    }

    private static String orDefault(JsonNode n, String fallback) {
        return truthy(n) ? (n.isValueNode() ? n.asText() : n.toString()) : fallback;
    }

    /** JavaScript truthiness of a JSON value. */
    static boolean truthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isBoolean()) return n.booleanValue();
        if (n.isNumber()) return n.doubleValue() != 0 && !Double.isNaN(n.doubleValue());
        if (n.isTextual()) return !n.textValue().isEmpty();
        return true;
    }

    private static JsonNode arrayOrEmpty(JsonNode n) {
        return n != null && n.isArray() ? n : NF.arrayNode();
    }

    private static JsonNode orEmptyObject(JsonNode n) {
        return n == null ? NF.objectNode() : n;
    }

    /** <code>Number(x)</code> as used for currentSectionIndex in /chat (default 0 when undefined). */
    private static String sectionIndexNumber(JsonNode n) {
        if (n == null || n.isNull()) return "0";
        if (n.isNumber()) return numberString(n.doubleValue());
        if (n.isTextual()) {
            String s = n.textValue().strip();
            if (s.isEmpty()) return "0";
            try {
                return numberString(Double.parseDouble(s));
            } catch (NumberFormatException e) {
                return "NaN";
            }
        }
        return n.isBoolean() ? (n.booleanValue() ? "1" : "0") : "NaN";
    }

    private static String numberString(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (d == Math.rint(d) && !Double.isInfinite(d)) return String.valueOf((long) d);
        return String.valueOf(d);
    }

    /** <code>parseInt(x, 10)</code> as used in /chat-with-doc (default 0 when undefined). */
    private static String parseIntString(String s) {
        if (s == null) return "0";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*([+-]?\\d+)").matcher(s);
        return m.find() ? String.valueOf(Long.parseLong(m.group(1).replace("+", ""))) : "NaN";
    }

    private JsonNode parseJsonOrNull(String s) {
        if (s == null) return null;
        try {
            JsonNode n = objectMapper.readTree(s);
            return n == null || n.isMissingNode() || n.isNull() ? null : n;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private JsonNode parseOrEmpty(String content, String label) {
        try {
            return formGenerationService.parseModelJson(content);
        } catch (IllegalArgumentException e) {
            log.error("{} JSON parsing error: {}", label, e.getMessage());
            return NF.objectNode();
        }
    }

    private String structureSummary(JsonNode sections, String fallback) {
        if (!truthy(sections)) return fallback;
        if (!sections.isArray()) return fallback;
        if (sections.isEmpty()) return "[]";
        return pretty(parseSummary(sections));
    }

    private JsonNode parseSummary(JsonNode sections) {
        try {
            return objectMapper.readTree(formGenerationService.summarizeFormStructure(sections));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String listSummary(JsonNode context, String name, String prefix) {
        JsonNode list = context == null ? null : context.get(name);
        return list != null && list.isArray() && !list.isEmpty() ? prefix + pretty(list) : "";
    }

    private String compact(JsonNode n) {
        try {
            return objectMapper.writeValueAsString(n);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** <code>JSON.stringify(value, null, 2)</code>-style output. */
    private String pretty(JsonNode n) {
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        try {
            return objectMapper.writer(printer).writeValueAsString(n);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode firstTruthy(JsonNode node, String a, String b) {
        JsonNode x = node == null ? null : node.get(a);
        if (truthy(x)) return x;
        JsonNode y = node == null ? null : node.get(b);
        return truthy(y) ? y : null;
    }

    /** Flat list of { id, label, type } from a form structure object. */
    private ArrayNode flattenFields(JsonNode formStructure) {
        ArrayNode fields = NF.arrayNode();
        JsonNode sections = firstTruthy(formStructure, "sections", "Sections");
        if (sections != null && sections.isArray()) {
            for (JsonNode s : sections) {
                JsonNode fs = firstTruthy(s, "fields", "Fields");
                if (fs == null || !fs.isArray()) continue;
                for (JsonNode f : fs) {
                    ObjectNode o = NF.objectNode();
                    JsonNode id = truthy(f.get("id")) ? f.get("id") : f.get("label");
                    if (id != null) o.set("id", id);
                    if (f.has("label")) o.set("label", f.get("label"));
                    if (f.has("type")) o.set("type", f.get("type"));
                    fields.add(o);
                }
            }
        }
        return fields;
    }

    /** Fields grouped by section for the filler prompts. */
    private ArrayNode buildSectionFields(JsonNode formStructure) {
        ArrayNode out = NF.arrayNode();
        JsonNode sections = firstTruthy(formStructure, "sections", "Sections");
        if (sections == null || !sections.isArray()) return out;
        int i = 0;
        for (JsonNode s : sections) {
            ObjectNode so = out.addObject();
            JsonNode title = s.get("title");
            so.put("section", truthy(title) ? title.asText() : "Section " + (i + 1));
            ArrayNode fields = so.putArray("fields");
            JsonNode fs = firstTruthy(s, "fields", "Fields");
            if (fs != null && fs.isArray()) {
                for (JsonNode f : fs) {
                    ObjectNode fo = fields.addObject();
                    JsonNode id = truthy(f.get("id")) ? f.get("id") : f.get("label");
                    if (id != null) fo.set("id", id);
                    if (f.has("label")) fo.set("label", f.get("label"));
                    if (f.has("type")) fo.set("type", f.get("type"));
                    if (f.has("required")) fo.set("required", f.get("required"));
                    if (f.has("options")) fo.set("options", f.get("options"));
                }
            }
            i++;
        }
        return out;
    }

    private ArrayNode buildUnfilledFields(ArrayNode allSectionFields, JsonNode currentFormData) {
        ArrayNode unfilled = NF.arrayNode();
        for (JsonNode section : allSectionFields) {
            for (JsonNode field : section.get("fields")) {
                JsonNode idNode = field.get("id");
                JsonNode value = idNode == null || currentFormData == null ? null : currentFormData.get(idNode.asText());
                if (!isFilled(value)) {
                    ObjectNode copy = ((ObjectNode) field).deepCopy();
                    copy.set("section", section.get("section"));
                    unfilled.add(copy);
                }
            }
        }
        return unfilled;
    }

    /** <code>!(!v || v.toString().trim() === '')</code>. */
    private static boolean isFilled(JsonNode v) {
        if (!truthy(v)) return false;
        return !jsToString(v).strip().isEmpty();
    }

    private static String jsToString(JsonNode v) {
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            for (Iterator<JsonNode> it = v.elements(); it.hasNext(); ) {
                JsonNode e = it.next();
                parts.add(e.isNull() ? "" : jsToString(e));
            }
            return String.join(",", parts);
        }
        if (v.isObject()) return "[object Object]";
        return v.asText();
    }

    /** Normalizes a model "fills" object into { fieldId: { value, source } }. */
    ObjectNode normalizeFills(JsonNode rawFills, String defaultSource) {
        ObjectNode fills = NF.objectNode();
        if (rawFills == null || !rawFills.isObject()) return fills;
        for (Iterator<Map.Entry<String, JsonNode>> it = rawFills.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode entry = e.getValue();
            if (entry != null && entry.isObject() && entry.has("value")) {
                ObjectNode f = fills.putObject(e.getKey());
                f.set("value", entry.get("value"));
                JsonNode source = entry.get("source");
                f.put("source", truthy(source) ? source.asText() : defaultSource);
            } else if (entry != null && !entry.isNull() && !(entry.isTextual() && entry.textValue().isEmpty())) {
                ObjectNode f = fills.putObject(e.getKey());
                f.put("value", jsToString(entry));
                f.put("source", defaultSource);
            }
        }
        return fills;
    }

    /** Names of the available tools; handy for diagnostics. */
    public List<String> toolNames() {
        return FormTools.toolNames();
    }
}
