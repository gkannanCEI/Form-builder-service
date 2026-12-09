package com.formbuilder.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.ai.ChatModelClient.ChatRequest;
import com.formbuilder.ai.ChatModelClient.ChatResult;
import com.formbuilder.ai.ChatModelClient.ImagePart;
import com.formbuilder.ai.ChatModelClient.ToolCall;
import com.formbuilder.ai.ChatModelClient.ToolSpec;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.service.DocumentTextExtractor;
import com.formbuilder.service.FormGenerationService;
import com.formbuilder.service.FormGenerationService.DocImage;
import com.formbuilder.service.FormGenerationService.GenerateParams;
import com.formbuilder.service.FormGenerationService.AssistantResponse;
import com.formbuilder.service.FormGenerationService.ModelInvoker;
import com.formbuilder.service.FormGenerationService.NormalizedField;
import com.formbuilder.service.FormGenerationService.NormalizedForm;
import com.formbuilder.service.FormGenerationService.NormalizedSection;
import com.formbuilder.service.FormStructureSyncService;
import com.formbuilder.vector.VectorStore;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Business logic of the AI endpoints (controllers/aiController.js): form-creation wizard (start / clarify /
 * outline / generate), auto-fill, the form builder chat (plain and with a document), field suggestion and the
 * form filler copilot (plain and with a document). The model is reached only through {@link ChatModelClient}.
 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final int DOC_LIMIT = 8000;
    private static final Pattern LEADING_INT = Pattern.compile("^\\s*([+-]?\\d+)");

    /** Failure carrying the HTTP status to answer with ({ "error": message }). */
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

    /** An uploaded document (multer memory storage equivalent). */
    public record Upload(byte[] data, String contentType, String originalName) {
        public String mimetype() {
            return contentType == null ? "" : contentType;
        }

        public String name() {
            return originalName == null ? "" : originalName;
        }
    }

    private record Extracted(String text, List<DocImage> images) {
    }

    private final ChatModelClient model;
    private final FormGenerationService generation;
    private final VectorStore vectors;
    private final DocumentTextExtractor extractor;
    private final AiSessionStore sessions;
    private final FormRepository formRepository;
    private final FormStructureSyncService syncService;
    private final ObjectMapper mapper;

    public AiService(ChatModelClient model, FormGenerationService generation, VectorStore vectors,
                     DocumentTextExtractor extractor, AiSessionStore sessions, FormRepository formRepository,
                     FormStructureSyncService syncService, ObjectMapper mapper) {
        this.model = model;
        this.generation = generation;
        this.vectors = vectors;
        this.extractor = extractor;
        this.sessions = sessions;
        this.formRepository = formRepository;
        this.syncService = syncService;
        this.mapper = mapper;
    }

    // ───────────────────────────────────────────────────────────── POST /start

    public Map<String, Object> startIngestion(Long userId, JsonNode body) {
        String input = str(get(body, "input"));
        String sessionId = sessions.newSessionId();

        List<VectorStore.SearchHit> relevant = vectors.search(input, userId, 5);
        String knowledgeContext = relevant.isEmpty() ? ""
                : "Relevant information from your knowledge base:\n"
                + relevant.stream().map(k -> "- " + k.content()).collect(Collectors.joining("\n")) + "\n\n";

        String systemPrompt = "You are an AI Form Assistant. Your goal is to help the user create a comprehensive form.\n"
                + knowledgeContext
                + "Based on the user's input: \"" + input + "\", analyze the requirements and ask 2-3 clarifying questions to understand the required sections and fields better. \n"
                + "Incorporate any relevant details from the knowledge base provided above if they apply to the form being created.";

        ChatResult response = model.chat(ChatRequest.text(null, systemPrompt, 0.7));

        AiSessionStore.Session session = new AiSessionStore.Session(userId);
        session.add("system", systemPrompt);
        session.add("assistant", response.content());
        session.setPhase("clarification");
        sessions.put(sessionId, session);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("sessionId", sessionId);
        res.put("message", response.content());
        res.put("phase", "clarification");
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /clarify

    public Map<String, Object> clarify(Long userId, JsonNode body) {
        String sessionId = textOrNull(get(body, "sessionId"));
        AiSessionStore.Session session = requireSession(sessionId, userId);
        String input = str(get(body, "input"));

        String fullPrompt = conversationHistory(session) + "\n\nUser: " + input
                + "\n\nProvide a helpful response to continue the form creation process.";
        ChatResult response = model.chat(ChatRequest.text(null, fullPrompt, 0.7));

        session.add("user", input);
        session.add("assistant", response.content());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", response.content());
        res.put("phase", "clarification");
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /outline

    public Map<String, Object> generateOutline(Long userId, JsonNode body) {
        String sessionId = textOrNull(get(body, "sessionId"));
        AiSessionStore.Session session = requireSession(sessionId, userId);

        String prompt = "Based on the following conversation, propose a high-level outline for a form.\n\n"
                + "Conversation:\n" + conversationHistory(session) + "\n\n"
                + "GROUPING RULES (follow strictly):\n"
                + "1. Propose sections that group related questions by theme (e.g. \"Personal Information\", \"Contact Details\") \u2014 never propose a section for a single unrelated question.\n"
                + "2. Avoid empty or duplicate sections \u2014 do not repeat the same theme twice under different wording.\n"
                + "3. For vague or short conversations, infer a standard, sensible outline for the type of form being requested.\n\n"
                + "Return ONLY a valid JSON object with this exact structure, and nothing else:\n"
                + "{\n  \"title\": \"Form Title\",\n  \"description\": \"Brief description of the form\",\n  \"sections\": [\n"
                + "    { \"title\": \"Section Title\", \"purpose\": \"Brief purpose of this section\" }\n  ]\n}";

        ChatResult response = model.chat(ChatRequest.text(null, prompt, 0.3));

        JsonNode parsed;
        try {
            parsed = generation.parseModelJson(response.content());
        } catch (IllegalArgumentException parseError) {
            log.error("AI Outline JSON parsing error: {}", parseError.getMessage());
            throw new IllegalStateException("AI failed to generate a valid outline.");
        }

        String title = textOrNull(parsed.get("title"));
        String description = textOrNull(parsed.get("description"));
        ObjectNode outline = NF.objectNode();
        outline.put("title", title != null && !title.isBlank() ? title.strip() : "Untitled Form");
        outline.put("description", description != null ? description.strip() : "");
        ArrayNode outSections = outline.putArray("sections");
        Set<String> seen = new HashSet<>();
        JsonNode rawSections = parsed.get("sections");
        if (rawSections != null && rawSections.isArray()) {
            for (JsonNode s : rawSections) {
                String t = textOrNull(s == null ? null : s.get("title"));
                if (t == null || t.isBlank()) continue;
                if (!seen.add(t.strip().toLowerCase(Locale.ROOT))) continue;
                String purpose = textOrNull(s.get("purpose"));
                ObjectNode so = outSections.addObject();
                so.put("title", t.strip());
                so.put("purpose", purpose != null ? purpose.strip() : "");
            }
        }
        if (outSections.isEmpty()) {
            ObjectNode so = outSections.addObject();
            so.put("title", "General Information");
            so.put("purpose", "General questions for this form.");
        }

        session.setOutline(outline);
        session.setPhase("outline");
        sessions.put(sessionId, session);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("outline", outline);
        res.put("phase", "outline");
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /generate

    public Map<String, Object> generateForm(Long userId, JsonNode body) {
        String sessionId = textOrNull(get(body, "sessionId"));
        AiSessionStore.Session session = requireSession(sessionId, userId);
        JsonNode approved = get(body, "approvedOutline");
        JsonNode outline = truthy(approved) ? approved : session.getOutline();

        String prompt = "Based on the conversation and the approved outline below, generate the full form structure in JSON format.\n\n"
                + "Approved Outline:\n" + (outline == null ? "undefined" : json(outline)) + "\n\n"
                + "Conversation History:\n" + conversationHistory(session) + "\n\n"
                + "CRITICAL GROUPING RULES (follow strictly \u2014 these determine form quality):\n"
                + "1. Group related questions into the SAME section by theme. Never create a section for a single unrelated question.\n"
                + "2. Avoid empty or duplicate sections \u2014 never repeat the same section theme twice under different wording.\n"
                + "3. Ensure every section contains at least one meaningful field.\n"
                + "4. Preserve the order and intent of the approved outline above.\n\n"
                + "The output must be a valid JSON object with the following structure:\n"
                + "{\n  \"title\": \"Form Title\",\n  \"description\": \"Form Description\",\n  \"sections\": [\n    {\n      \"title\": \"Section Title\",\n      \"fields\": [\n        {\n"
                + "          \"label\": \"Field Label\",\n          \"type\": \"" + String.join("|", FormGenerationService.FIELD_TYPES) + "\",\n"
                + "          \"required\": true/false,\n          \"options\": [] (only for select/checkbox)\n        }\n      ]\n    }\n  ]\n}\n\n"
                + "Return ONLY the JSON.";

        ChatResult response = model.chat(ChatRequest.text(null, prompt, 0.2));

        JsonNode raw;
        try {
            raw = generation.parseModelJson(response.content());
        } catch (IllegalArgumentException parseError) {
            log.error("AI JSON parsing error: {}", parseError.getMessage());
            throw new IllegalStateException("AI failed to generate a valid form structure.");
        }

        NormalizedForm normalized = generation.normalizeGeneratedForm(raw);
        if (normalized.sections().isEmpty()) {
            throw new IllegalStateException("AI failed to generate a valid form structure with at least one section.");
        }

        Map<String, Object> structure = new LinkedHashMap<>();
        structure.put("sections", sectionsToMaps(normalized));

        Form form = new Form();
        form.setTitle(normalized.title());
        form.setDescription(normalized.description());
        form.setStructure(structure);
        form.setCreatorId(session.getUserId());
        form = formRepository.save(form);

        FormStructureSyncService.SyncedResult synced = syncService.syncFormStructure(form.getId(), structure,
                new ArrayList<>(), normalized.title());
        form.setStructure(synced.structure());
        form = formRepository.save(form);

        sessions.remove(sessionId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("formId", form.getId());
        res.put("structure", synced.structure());
        return res;
    }

    private static List<Map<String, Object>> sectionsToMaps(NormalizedForm form) {
        List<Map<String, Object>> sections = new ArrayList<>();
        for (NormalizedSection s : form.sections()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("title", s.title());
            List<Map<String, Object>> fields = new ArrayList<>();
            for (NormalizedField f : s.fields()) {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("label", f.label());
                fm.put("type", f.type());
                fm.put("required", f.required());
                fm.put("isSupplement", f.isSupplement());
                fm.put("options", new ArrayList<>(f.options()));
                fields.add(fm);
            }
            sm.put("fields", fields);
            sections.add(sm);
        }
        return sections;
    }

    // ───────────────────────────────────────────────────────────── POST /fill

    public Map<String, Object> autoFill(Long userId, JsonNode body) {
        JsonNode formStructure = get(body, "formStructure");
        JsonNode contextText = get(body, "contextText");

        ArrayNode fields = flattenFields(formStructure);
        ArrayNode labels = NF.arrayNode();
        fields.forEach(f -> labels.add(f.get("label") == null ? NF.nullNode() : f.get("label")));
        List<VectorStore.SearchHit> kbResults = vectors.search(json(labels), userId, 10);
        String kbContext = kbResults.stream().map(VectorStore.SearchHit::content).collect(Collectors.joining("\n"));
        String docContext = truthy(contextText) ? "\nDocument context: " + str(contextText) : "";

        String prompt = "You are an AI assistant helping to fill a form. \n"
                + "    Based on the context provided, extract the most likely values for each field. \n"
                + "    Also, identify the source for each value (either 'kb' for knowledge base or 'doc' for document context).\n"
                + "    \n    Knowledge Base Context:\n    " + kbContext + "\n    \n"
                + "    Document Context:\n    " + docContext + "\n    \n"
                + "    Fields:\n    " + json(fields) + "\n    \n"
                + "    Return a JSON object where keys are the EXACT field IDs provided in the 'Fields' array above, and values are objects containing 'value' and 'source'.\n"
                + "    Example: { \"uuid-1234\": { \"value\": \"John Doe\", \"source\": \"kb\" } }\n"
                + "    If a value is not found for a field ID, omit it from the object.\n"
                + "    Return ONLY the JSON.";

        ChatResult response = model.chat(ChatRequest.text(null, prompt, 0.7));

        JsonNode results;
        try {
            results = generation.parseModelJson(response.content());
        } catch (IllegalArgumentException parseError) {
            // Non-fatal: an unfilled form is still usable.
            log.error("Auto-fill JSON parsing error: {}", parseError.getMessage());
            results = NF.objectNode();
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("results", results);
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /chat

    public Map<String, Object> chat(Long userId, JsonNode body) {
        String sessionId = textOrNull(get(body, "sessionId"));
        JsonNode inputNode = get(body, "input");
        String input = str(inputNode);
        JsonNode currentField = get(body, "currentField");
        JsonNode formContext = get(body, "formContext");
        JsonNode csi = get(body, "currentSectionIndex");

        AiSessionStore.Session session = sessions.getOrCreate(sessionId, userId);
        String defaultSectionIndex = csi == null ? "0" : jsNumber(csi);

        String fieldInfo = truthy(currentField)
                ? "\nFocused field: \"" + str(get(currentField, "label")) + "\" (" + str(get(currentField, "type")) + ")." : "";
        List<VectorStore.SearchHit> kbResults = vectors.search(input, session.getUserId(), 3);
        String kbContext = kbResults.isEmpty() ? ""
                : "\nKnowledge base context:\n" + kbResults.stream().map(VectorStore.SearchHit::content).collect(Collectors.joining("\n"));
        String history = chatHistory(session);

        JsonNode sections = get(formContext, "sections");
        String formStructureSummary = truthy(sections) ? generation.summarizeFormStructure(sections) : "No sections yet.";
        String processRulesSummary = nonEmptyArray(get(formContext, "validationRules"))
                ? "\nExisting process-level rules:\n" + pretty(get(formContext, "validationRules")) : "";
        String overrideCodesSummary = nonEmptyArray(get(formContext, "overrideCodes"))
                ? "\nExisting override codes:\n" + pretty(get(formContext, "overrideCodes")) : "";
        String formTitle = truthy(get(formContext, "title")) ? str(get(formContext, "title")) : "Untitled";

        String systemPrompt = "You are an AI Form Builder assistant. Use the provided tools to modify the form based on the user's request.\n\n"
                + "Form title: \"" + formTitle + "\"\n"
                + "Active section index: " + defaultSectionIndex + "\n"
                + fieldInfo + "\n"
                + "Full form structure (all sections and fields):\n" + formStructureSummary + "\n"
                + processRulesSummary + overrideCodesSummary + "\n"
                + kbContext + "\n"
                + (history.isEmpty() ? "" : "\nConversation so far:\n" + history) + "\n\n"
                + "Rules:\n"
                + "- Default sectionIndex is " + defaultSectionIndex + " unless the user specifies another section.\n"
                + "- fieldId must always be the exact field label as shown in the form structure above (e.g. \"Full Name\") \u2014 never a UUID.\n"
                + "- For select/radio/checkbox fields, always include an options array.\n"
                + "- You may call multiple tools in one turn.\n"
                + "- After calling tools, reply with a brief natural-language confirmation.\n"
                + "- Use add_field to add a new field, remove_field to delete a field.\n"
                + "- Use add_section to add a new section, remove_section to delete a section (cannot remove the last section).\n"
                + "- When adding sections, group related fields into the SAME section by theme \u2014 never create a new section for a single question/field unless it is genuinely unrelated to every existing section.\n"
                + "- Use set_field_validation to add constraints (min/max length, numeric range, date range, regex) to a specific field.\n"
                + "- Use add_process_rule to add a submission-gating rule (runs at final submit). Use severity \"error\" to hard-block or \"warning\" to allow manager override.\n"
                + "- Use add_page_rule to add a cross-field check that must pass before the user can advance to the next section.\n"
                + "- Use add_override_code to register a manager code that satisfies a specific warning-severity process rule.\n"
                + "- If the user asks to add or mark a question as supplemental, a supplement field, or \"in supplement field part\" / \"under supplement section\" / \"as supplementary question\", make sure to set the isSupplement property to true on the add_field or update_field tool call.";

        // Centralized intent classification: only "edit_form" falls through to the tool-calling flow.
        try {
            AssistantResponse result = generation.generateAssistantResponse(new GenerateParams(invoker(0.2), "text", input,
                    List.of(), "", formTitle, arrayOrEmpty(sections), kbContext, history));
            if (!"edit_form".equals(result.intent())) {
                session.add("user", input);
                session.add("assistant", result.reply());
                session.trimTo(10);
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("message", result.reply());
                res.put("actions", result.actions());
                res.put("source", "build_form".equals(result.intent()) && !kbResults.isEmpty() ? "kb"
                        : ("build_form".equals(result.intent()) ? "ai" : "chat"));
                return res;
            }
        } catch (Exception classificationError) {
            log.error("[AI Chat] Intent classification/generation failed, falling back to tool-calling flow: {}",
                    classificationError.getMessage());
        }

        ChatResult response = model.chat(new ChatRequest(systemPrompt, input, List.of(), FormTools.ALL_FORM_TOOLS, 0.7));
        List<ObjectNode> actions = FormTools.executeToolCalls(response.toolCalls());

        String content = response.content().strip();
        String message = !content.isEmpty() ? content
                : !actions.isEmpty() ? "Done \u2014 applied " + actions.size() + " change(s) to your form."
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

    // ───────────────────────────────────────────────────────────── POST /chat-with-doc

    public Map<String, Object> chatWithDocument(Long userId, Map<String, String> params, Upload file) {
        if (file == null) {
            throw new AiException(400, "No document uploaded");
        }
        String sessionId = params.get("sessionId");
        String inputRaw = params.get("input");
        String input = inputRaw == null ? "" : inputRaw;

        Extracted extracted;
        try {
            extracted = extractTextFromFile(file);
        } catch (Exception extractErr) {
            log.error("Document extraction error: {}", extractErr.getMessage());
            throw new AiException(422, "Could not extract text from the uploaded document.");
        }
        String docText = extracted.text() == null ? "" : extracted.text();
        List<DocImage> docImages = extracted.images();
        if (docText.length() > DOC_LIMIT) {
            docText = docText.substring(0, DOC_LIMIT) + "\n[Document truncated for length]";
        }

        AiSessionStore.Session session = sessions.getOrCreate(sessionId, userId);
        String defaultSectionIndex = params.containsKey("currentSectionIndex") ? parseInt(params.get("currentSectionIndex")) : "0";

        JsonNode formContext = parseJsonParam(params.get("formContext"), null);
        JsonNode currentField = parseJsonParam(params.get("currentField"), null);

        String fieldInfo = truthy(currentField)
                ? "\nFocused field: \"" + str(get(currentField, "label")) + "\" (" + str(get(currentField, "type")) + ")." : "";

        String kbContext = "";
        boolean standaloneImage = file.mimetype().startsWith("image/");
        if (!standaloneImage) {
            try {
                String q = !input.isEmpty() ? input : docText.substring(0, Math.min(500, docText.length()));
                List<VectorStore.SearchHit> kb = vectors.search(q, session.getUserId(), 3);
                kbContext = kb.isEmpty() ? ""
                        : "\nKnowledge base:\n" + kb.stream().map(VectorStore.SearchHit::content).collect(Collectors.joining("\n"));
            } catch (Exception err) {
                log.error("Milvus search error (non-fatal): {}", err.getMessage());
            }
        }

        String history = chatHistory(session);
        JsonNode sections = get(formContext, "sections");
        String formStructureSummary = truthy(sections) ? generation.summarizeFormStructure(sections) : "No sections yet";
        String processRulesSummary = nonEmptyArray(get(formContext, "validationRules"))
                ? "\nExisting process-level rules:\n" + pretty(get(formContext, "validationRules")) : "";
        String userMessage = !input.isEmpty() ? input : "Please analyse this document and help me with my form.";
        String formTitle = truthy(get(formContext, "title")) ? str(get(formContext, "title")) : "Untitled";
        String uploadedTag = "[Uploaded: " + file.name() + "] " + userMessage;

        try {
            AssistantResponse result = generation.generateAssistantResponse(new GenerateParams(invoker(0.2), "document",
                    userMessage, docImages, docText, formTitle, arrayOrEmpty(sections), kbContext, history));
            if (!"edit_form".equals(result.intent())) {
                session.add("user", uploadedTag);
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

        String imageDescriptions = docImages.isEmpty() ? ""
                : "\n--- ATTACHED IMAGES: ---\nWe have extracted " + docImages.size() + " image(s) from the document: "
                + docImages.stream().map(DocImage::name).collect(Collectors.joining(", ")) + ".\n"
                + "These image(s) are attached to this message and are visible to you. Please analyze them for form structures, mockup designs, layout, or field data.\n--- END ---";

        boolean htmlHints = docText.contains("<form") || docText.contains("<input") || docText.contains("<select")
                || docText.contains("<textarea");

        String systemPrompt = "You are an AI Form Builder assistant. The user has uploaded a document: \"" + file.name() + "\".\n\n"
                + "Form title: \"" + formTitle + "\"\n"
                + "Active section index: " + defaultSectionIndex + "\n"
                + fieldInfo + "\n"
                + "Full form structure (all sections and fields):\n" + formStructureSummary + "\n"
                + processRulesSummary + "\n"
                + kbContext + "\n"
                + (history.isEmpty() ? "" : "\nConversation so far:\n" + history) + "\n\n"
                + "--- DOCUMENT TEXT CONTENT ---\n" + docText + "\n--- END ---\n"
                + imageDescriptions + "\n\n"
                + "Instructions:\n"
                + "- If the form already has fields, use update_field (with a \"value\" argument) to fill them from the document text or attached images.\n"
                + "- If the form has no fields yet, use add_section and add_field to build the form structure from the document structure and design.\n"
                + "- Group related fields into the SAME section by theme (e.g. \"Full Name\", \"Date of Birth\" -> \"Personal Information\"; \"Email\", \"Phone\" -> \"Contact Details\"). NEVER create a new section for a single field \u2014 a section must contain at least 2 related fields unless the document truly has only one field overall. Do not create duplicate sections for the same theme.\n"
                + (docImages.size() > 1
                ? "- Multiple images (" + docImages.size() + ") were extracted from this document: treat EACH image as EXACTLY ONE section, in order, using a title inferred from that image's content. Extract every field visible in an image into that image's own section \u2014 never merge two images into one section or split one image's fields across sections."
                : "") + "\n"
                + (htmlHints
                ? "- For HTML documents: Extract form structure from HTML tags (form, input, select, textarea, label, etc.) and create corresponding fields."
                : "") + "\n"
                + "- Use remove_field to delete a field, remove_section to delete a section (cannot remove the last section).\n"
                + "- Default sectionIndex is " + defaultSectionIndex + ".\n"
                + "- fieldId must be the exact field label as shown in the form structure above \u2014 never a UUID.\n"
                + "- If the document structure, attached images, or user indicates that certain fields/questions are supplemental, supplementary, or are under a \"Supplement Section\" / \"Supplement Part\" / \"Supplement Field Part\" / \"Supplement questions\", make sure to set the isSupplement property to true on the add_field or update_field tool call.\n"
                + "- You may call multiple tools in one turn.\n"
                + "- Use set_field_validation to add constraints to a field (min/max length, numeric range, date range, regex).\n"
                + "- Use add_process_rule to add a submission-gating rule with severity \"error\" (hard block) or \"warning\" (overridable).\n"
                + "- Use add_page_rule to add a cross-field check enforced before advancing to the next section.\n"
                + "- After calling tools, reply with a brief confirmation.";

        ChatResult response;
        if (!docImages.isEmpty()) {
            response = model.chat(new ChatRequest(null, systemPrompt + "\n\n" + userMessage, toImageParts(docImages),
                    FormTools.ALL_FORM_TOOLS, 0.7));
        } else {
            response = model.chat(new ChatRequest(systemPrompt, userMessage, List.of(), FormTools.ALL_FORM_TOOLS, 0.7));
        }

        List<ObjectNode> actions = FormTools.executeToolCalls(response.toolCalls());
        String content = response.content().strip();
        String message = !content.isEmpty() ? content
                : !actions.isEmpty() ? "Applied " + actions.size() + " change(s) from \"" + file.name() + "\"."
                : "Document processed.";

        session.add("user", uploadedTag);
        session.add("assistant", message);
        session.trimTo(10);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        res.put("actions", actions);
        res.put("source", "document");
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /suggest-field

    public JsonNode suggestField(JsonNode body) {
        String fieldLabel = str(get(body, "fieldLabel"));
        String prompt = "You are an AI Form Builder assistant.\n"
                + "    A user is adding a field with the label: \"" + fieldLabel + "\".\n"
                + "    Suggest the most appropriate field type and validation rules (regex pattern, min, max) for this field.\n\n"
                + "    Available field types: " + String.join(", ", FormGenerationService.FIELD_TYPES) + "\n\n"
                + "    Return a JSON object with the following structure:\n    {\n"
                + "      \"type\": \"suggested type\",\n      \"validation\": {\n        \"regex\": \"regex pattern if applicable\",\n"
                + "        \"message\": \"error message if validation fails\",\n        \"min\": number or null,\n        \"max\": number or null\n      },\n"
                + "      \"reasoning\": \"brief explanation of why these were suggested\"\n    }\n\n    Return ONLY the JSON.";

        ChatResult response = model.chat(ChatRequest.text(null, prompt, 0.7));

        JsonNode parsed;
        try {
            parsed = generation.parseModelJson(response.content());
        } catch (IllegalArgumentException parseError) {
            log.error("Field suggestion JSON parsing error: {}", parseError.getMessage());
            throw new IllegalStateException("AI failed to generate a valid field suggestion.");
        }
        ObjectNode suggestions = parsed instanceof ObjectNode o ? o : NF.objectNode();
        JsonNode type = suggestions.get("type");
        if (type == null || !type.isTextual() || !FormGenerationService.FIELD_TYPES.contains(type.textValue().strip())) {
            suggestions.put("type", "text");
        }
        return suggestions;
    }

    // ───────────────────────────────────────────────────────────── POST /filler-chat

    public Map<String, Object> fillerChat(Long userId, JsonNode body) {
        String sessionId = textOrNull(get(body, "sessionId"));
        JsonNode inputNode = get(body, "input");
        JsonNode formStructure = get(body, "formStructure");
        JsonNode currentFormData = get(body, "currentFormData");
        JsonNode primaryData = get(body, "primaryData");
        boolean usePrimaryData = truthy(get(body, "usePrimaryData"));
        boolean useKnowledgeBase = truthy(get(body, "useKnowledgeBase"));

        AiSessionStore.Session session = sessions.getOrCreate(sessionId, userId);

        ArrayNode allSectionFields = sectionFields(formStructure);
        ArrayNode unfilled = unfilledFields(allSectionFields, currentFormData);

        String history = chatHistory(session);
        boolean initialGreeting = !truthy(inputNode) || str(inputNode).strip().isEmpty();
        String input = inputNode == null ? "undefined" : str(inputNode);

        String primaryDataContext = usePrimaryData && truthy(primaryData)
                ? "\nPRIMARY USER DATA (Use this as the FIRST source of information):\n" + pretty(primaryData)
                + "\n\nIMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above.\n" : "";

        List<ToolSpec> toolDefs = useKnowledgeBase ? List.of(FormTools.KB_SEARCH_TOOL) : List.of();

        String prompt;
        if (initialGreeting) {
            prompt = "You are a friendly AI assistant helping a user fill out a form through natural conversation.\n\n"
                    + "All form fields grouped by section:\n" + json(allSectionFields) + "\n\n"
                    + "Unfilled fields (" + unfilled.size() + " total):\n" + json(unfilled) + "\n\n"
                    + "Instructions:\n"
                    + "- This is the START of the conversation. Greet the user warmly and briefly.\n"
                    + "- Tell them you're here to help fill out the form.\n"
                    + "- Mention they can provide information by typing, or use the \"Fill from Profile & KB\" button for automatic filling.\n"
                    + "- DO NOT fill any fields yet - just greet and wait for their input.\n"
                    + "- Return a JSON object with:\n  1. \"message\": your greeting message\n  2. \"fills\": {} (empty object)\n  3. \"nextQuestion\": true\n\n"
                    + "Example:\n{\n  \"message\": \"Hi! I'm here to help you fill out this form. You can answer the questions as we go, or click 'Fill from Profile & KB' to auto-fill from your saved information. What would you like to do?\",\n  \"fills\": {},\n  \"nextQuestion\": true\n}";
        } else {
            StringBuilder instructions = new StringBuilder("- Extract values from the user's response for any fields you can identify.\n");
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
            instructions.append("- Use source: ").append(String.join(" for PRIMARY DATA, ", sources)).append(" for user responses.\n");

            prompt = "You are a friendly AI assistant helping a user fill out a form through natural conversation.\n\n"
                    + primaryDataContext + "\n"
                    + (useKnowledgeBase ? "You have access to a tool called \"search_knowledge_base\" that lets you search the user's knowledge base for information." : "") + "\n\n"
                    + (history.isEmpty() ? "" : "Conversation so far:\n" + history + "\n") + "\n"
                    + "User's latest response: \"" + input + "\"\n\n"
                    + "All form fields grouped by section:\n" + json(allSectionFields) + "\n\n"
                    + "Unfilled fields (" + unfilled.size() + " remaining):\n" + json(unfilled) + "\n\n"
                    + "Instructions:\n" + instructions + "\n"
                    + "- Return a JSON object with:\n"
                    + "  1. \"message\": your acknowledgment + next question\n"
                    + "  2. \"fills\": object where keys are EXACT field IDs and values are { \"value\": \"...\", \"source\": " + String.join("|", sources) + " }\n"
                    + "  3. \"nextQuestion\": true if more fields remain, false if complete\n\n"
                    + "Example:\n{\n  \"message\": \"Got it! I've noted your name as John Doe. Now, what's your email address?\",\n  \"fills\": {\n    \"Full Name\": { \"value\": \"John Doe\", \"source\": \"user\" }\n  },\n  \"nextQuestion\": true\n}";
        }

        ChatResult response = model.chat(new ChatRequest(null, prompt, List.of(), toolDefs, 0.7));

        // Tool calls (knowledge base search) are executed, then the model is invoked again with the results.
        StringBuilder toolResults = new StringBuilder();
        for (ToolCall call : response.toolCalls()) {
            if (FormTools.KB_SEARCH_TOOL_NAME.equals(call.name())) {
                toolResults.append('\n').append(FormTools.searchKnowledgeBase(vectors, call.args(), userId)).append('\n');
            }
        }

        JsonNode parsed;
        String defaultSource;
        if (toolResults.length() > 0) {
            String followUp = prompt + "\n\nTool search results:\n" + toolResults
                    + "\n\nBased on the tool results above, now provide your response with the fills and message.";
            ChatResult finalResponse = model.chat(new ChatRequest(null, followUp, List.of(), toolDefs, 0.7));
            parsed = parseOrEmpty(finalResponse.content(), "Filler Chat (tool follow-up)");
            defaultSource = "kb";
        } else {
            parsed = parseOrEmpty(response.content(), "Filler Chat");
            defaultSource = "user";
        }

        ObjectNode fills = normalizeFills(get(parsed, "fills"), defaultSource);
        String message = messageOf(parsed);

        if (!initialGreeting) {
            session.add("user", input);
        }
        session.add("assistant", message == null ? "" : message);
        session.trimTo(20);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message != null ? message : "Let's continue filling out the form.");
        res.put("fills", fills);
        res.put("source", !fills.isEmpty() ? "kb" : "user");
        res.put("nextQuestion", nextQuestion(parsed));
        return res;
    }

    // ───────────────────────────────────────────────────────────── POST /filler-chat-with-doc

    public Map<String, Object> fillerChatWithDocument(Long userId, Map<String, String> params, Upload file) {
        if (file == null) {
            throw new AiException(400, "No document uploaded");
        }
        String sessionId = params.get("sessionId");
        String inputRaw = params.get("input");
        String input = inputRaw == null ? "" : inputRaw;

        Extracted extracted;
        try {
            extracted = extractTextFromFile(file);
        } catch (Exception err) {
            log.error("Document extraction error: {}", err.getMessage());
            throw new AiException(422, "Could not extract text from the uploaded document or image.");
        }
        String docText = extracted.text() == null ? "" : extracted.text();
        List<DocImage> docImages = extracted.images();
        if (docText.length() > DOC_LIMIT) {
            docText = docText.substring(0, DOC_LIMIT) + "\n[Document truncated]";
        }

        AiSessionStore.Session session = sessions.getOrCreate(sessionId, userId);

        JsonNode formStructure = parseJsonParam(params.get("formStructure"), null);
        JsonNode currentFormData = parseJsonParam(params.get("currentFormData"), NF.objectNode());
        JsonNode primaryData = parseJsonParam(params.get("primaryData"), null);

        ArrayNode allSectionFields = sectionFields(formStructure);
        ArrayNode unfilled = unfilledFields(allSectionFields, currentFormData);

        String primaryDataContext = truthy(primaryData)
                ? "\nPRIMARY USER DATA (Use this as the FIRST source of information):\n" + pretty(primaryData)
                + "\n\nIMPORTANT: Always prioritize filling fields from the PRIMARY USER DATA above before searching the knowledge base or document.\n" : "";

        String kbContext = "";
        if (!file.mimetype().startsWith("image/")) {
            try {
                List<VectorStore.SearchHit> kb = vectors.search(docText.substring(0, Math.min(500, docText.length())), userId, 5);
                kbContext = kb.isEmpty() ? ""
                        : "\nKnowledge Base:\n" + kb.stream().map(VectorStore.SearchHit::content).collect(Collectors.joining("\n"));
            } catch (Exception err) {
                log.error("Milvus search error (non-fatal): {}", err.getMessage());
            }
        }

        String history = chatHistory(session);
        String userMessage = !input.isEmpty() ? input : "Please fill the form fields from this document.";

        String imageDescriptions = docImages.isEmpty() ? ""
                : "\n--- ATTACHED IMAGES: ---\nWe have extracted " + docImages.size() + " image(s) from the document: "
                + docImages.stream().map(DocImage::name).collect(Collectors.joining(", ")) + ".\n"
                + "These image(s) are attached to this message and are visible to you. Please analyze them to help fill the form fields.\n--- END ---";

        String prompt = "You are a friendly AI assistant helping a user fill out a form from an uploaded document.\n"
                + primaryDataContext + "\n"
                + kbContext + "\n"
                + (history.isEmpty() ? "" : "\nConversation so far:\n" + history + "\n") + "\n\n"
                + "--- DOCUMENT TEXT CONTENT ---\n" + docText + "\n--- END ---\n"
                + imageDescriptions + "\n\n"
                + "All form fields grouped by section:\n" + json(allSectionFields) + "\n\n"
                + "Unfilled fields (" + unfilled.size() + " remaining):\n" + json(unfilled) + "\n\n"
                + "User message: \"" + userMessage + "\"\n\n"
                + "Instructions:\n"
                + "- FIRST PRIORITY: Fill fields from PRIMARY USER DATA if available.\n"
                + "- SECOND PRIORITY: Extract values from the document text or attached images.\n"
                + "- THIRD PRIORITY: Use knowledge base if relevant.\n"
                + "- Acknowledge what you filled naturally and ask about remaining unfilled fields conversationally.\n"
                + "- For each field, set source to 'primary' if from PRIMARY USER DATA, 'document' if from the document text or attached images, or 'kb' if from knowledge base.\n"
                + "- Return ONLY a JSON object with:\n"
                + "  1. \"message\": your acknowledgment + next question about remaining fields\n"
                + "  2. \"fills\": object where keys are EXACT field IDs and values are { \"value\": \"...\", \"source\": \"primary\"|\"document\"|\"kb\" }\n"
                + "  3. \"nextQuestion\": true if more fields remain, false if complete\n\n"
                + "Example:\n{\n  \"message\": \"I found your name in your profile and your email in the document! Now, what's your phone number?\",\n  \"fills\": {\n"
                + "    \"Full Name\": { \"value\": \"Jane Doe\", \"source\": \"primary\" },\n    \"Email\": { \"value\": \"[REDACTED_EMAIL]\", \"source\": \"document\" }\n  },\n  \"nextQuestion\": true\n}";

        ChatResult response = model.chat(new ChatRequest(null, prompt, toImageParts(docImages), List.of(), 0.7));

        JsonNode parsed = parseOrEmpty(response.content(), "Filler Chat With Document");
        ObjectNode fills = normalizeFills(get(parsed, "fills"), "document");
        String message = messageOf(parsed);

        session.add("user", "[Uploaded " + file.name() + "] " + userMessage);
        session.add("assistant", message == null ? "" : message);
        session.trimTo(20);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message != null ? message : "Extracted " + fills.size() + " field(s) from the document.");
        res.put("fills", fills);
        res.put("source", "document");
        res.put("nextQuestion", nextQuestion(parsed));
        return res;
    }

    // ───────────────────────────────────────────────────────────── Document extraction

    private Extracted extractTextFromFile(Upload file) {
        byte[] data = file.data() == null ? new byte[0] : file.data();
        String mimetype = file.mimetype();
        String name = file.name();

        if (mimetype.startsWith("image/")) {
            return new Extracted("[Image uploaded - will be analyzed by vision model]",
                    List.of(new DocImage(mimetype, Base64.getEncoder().encodeToString(data), name)));
        }
        if ("text/html".equals(mimetype) || name.endsWith(".html") || name.endsWith(".htm")) {
            return new Extracted(new String(data, StandardCharsets.UTF_8), List.of());
        }
        if ("application/pdf".equals(mimetype)) {
            return new Extracted(extractor.extractPdfText(data), List.of());
        }
        boolean docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(mimetype);
        if (docx || "application/msword".equals(mimetype)) {
            String text = extractor.extractDocxText(data);
            return new Extracted(text, docx ? extractDocxImages(data) : List.of());
        }
        return new Extracted(new String(data, StandardCharsets.UTF_8), List.of());
    }

    private List<DocImage> extractDocxImages(byte[] data) {
        try {
            List<DocImage> images = new ArrayList<>();
            for (DocumentTextExtractor.ExtractedImage img : extractor.extractDocxImages(data)) {
                String ext = DocumentTextExtractor.extensionOf(img.fileName() == null ? "" : img.fileName());
                if (!Set.of(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp").contains(ext)) continue;
                String mimetype = ".jpg".equals(ext) ? "image/jpeg" : "image/" + ext.substring(1);
                images.add(new DocImage(mimetype, Base64.getEncoder().encodeToString(img.data()), img.fileName()));
            }
            return images;
        } catch (Exception err) {
            log.error("Error extracting images from docx: {}", err.getMessage());
            return List.of();
        }
    }

    private static List<ImagePart> toImageParts(List<DocImage> images) {
        return images.stream().map(i -> new ImagePart(i.mimetype(), i.base64())).toList();
    }

    // ───────────────────────────────────────────────────────────── Model adapter

    /** Adapts {@link ChatModelClient} to the {@link ModelInvoker} contract of FormGenerationService. */
    private ModelInvoker invoker(double temperature) {
        return content -> {
            ChatRequest request;
            if (content.isArray()) {
                String text = "";
                List<ImagePart> images = new ArrayList<>();
                for (JsonNode part : content) {
                    String type = part.path("type").asText("");
                    if ("text".equals(type)) {
                        text = part.path("text").asText("");
                    } else if ("image_url".equals(type)) {
                        String url = part.path("image_url").path("url").asText("");
                        Matcher m = Pattern.compile("^data:([^;]+);base64,(.*)$", Pattern.DOTALL).matcher(url);
                        if (m.matches()) images.add(new ImagePart(m.group(1), m.group(2)));
                    }
                }
                request = new ChatRequest(null, text, images, List.of(), temperature);
            } else {
                request = ChatRequest.text(null, content.asText(), temperature);
            }
            return model.chat(request).content();
        };
    }

    // ───────────────────────────────────────────────────────────── Filler helpers

    private ObjectNode sectionFieldsEntry(JsonNode s, int i) {
        ObjectNode entry = NF.objectNode();
        JsonNode title = get(s, "title");
        entry.put("section", truthy(title) ? str(title) : "Section " + (i + 1));
        ArrayNode fields = entry.putArray("fields");
        JsonNode rawFields = firstTruthy(get(s, "fields"), get(s, "Fields"));
        if (rawFields != null && rawFields.isArray()) {
            for (JsonNode f : rawFields) {
                ObjectNode fo = fields.addObject();
                JsonNode id = firstTruthy(get(f, "id"), get(f, "label"));
                if (id != null) fo.set("id", id);
                setIfPresent(fo, "label", get(f, "label"));
                setIfPresent(fo, "type", get(f, "type"));
                setIfPresent(fo, "required", get(f, "required"));
                setIfPresent(fo, "options", get(f, "options"));
            }
        }
        return entry;
    }

    private ArrayNode sectionFields(JsonNode formStructure) {
        ArrayNode out = NF.arrayNode();
        JsonNode sections = firstTruthy(get(formStructure, "sections"), get(formStructure, "Sections"));
        if (sections != null && sections.isArray()) {
            int i = 0;
            for (JsonNode s : sections) {
                out.add(sectionFieldsEntry(s, i++));
            }
        }
        return out;
    }

    private ArrayNode flattenFields(JsonNode formStructure) {
        ArrayNode out = NF.arrayNode();
        JsonNode sections = firstTruthy(get(formStructure, "sections"), get(formStructure, "Sections"));
        if (sections != null && sections.isArray()) {
            for (JsonNode s : sections) {
                JsonNode fields = firstTruthy(get(s, "fields"), get(s, "Fields"));
                if (fields == null || !fields.isArray()) continue;
                for (JsonNode f : fields) {
                    ObjectNode fo = out.addObject();
                    JsonNode id = firstTruthy(get(f, "id"), get(f, "label"));
                    if (id != null) fo.set("id", id);
                    setIfPresent(fo, "label", get(f, "label"));
                    setIfPresent(fo, "type", get(f, "type"));
                }
            }
        }
        return out;
    }

    private ArrayNode unfilledFields(ArrayNode allSectionFields, JsonNode currentFormData) {
        ArrayNode unfilled = NF.arrayNode();
        for (JsonNode section : allSectionFields) {
            for (JsonNode field : section.get("fields")) {
                JsonNode idNode = field.get("id");
                String key = idNode == null ? "undefined" : str(idNode);
                JsonNode value = get(currentFormData, key);
                if (!truthy(value) || jsToString(value).strip().isEmpty()) {
                    ObjectNode copy = ((ObjectNode) field).deepCopy();
                    copy.put("section", section.get("section").asText());
                    unfilled.add(copy);
                }
            }
        }
        return unfilled;
    }

    /** Normalizes a raw "fills" object into { fieldId: { value, source } }, defaulting missing sources. */
    private ObjectNode normalizeFills(JsonNode rawFills, String defaultSource) {
        ObjectNode fills = NF.objectNode();
        if (rawFills == null || !rawFills.isContainerNode()) return fills;
        Iterator<Map.Entry<String, JsonNode>> it;
        if (rawFills.isObject()) {
            it = rawFills.fields();
        } else {
            Map<String, JsonNode> indexed = new LinkedHashMap<>();
            int i = 0;
            for (JsonNode n : rawFills) indexed.put(String.valueOf(i++), n);
            it = indexed.entrySet().iterator();
        }
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode entry = e.getValue();
            if (entry != null && entry.isObject() && entry.has("value")) {
                ObjectNode f = fills.putObject(e.getKey());
                f.set("value", entry.get("value"));
                JsonNode source = entry.get("source");
                f.put("source", truthy(source) ? str(source) : defaultSource);
            } else if (entry != null && !entry.isNull() && !(entry.isTextual() && entry.textValue().isEmpty())) {
                ObjectNode f = fills.putObject(e.getKey());
                f.put("value", jsToString(entry));
                f.put("source", defaultSource);
            }
        }
        return fills;
    }

    private JsonNode parseOrEmpty(String content, String label) {
        try {
            return generation.parseModelJson(content);
        } catch (IllegalArgumentException parseError) {
            log.error("{} JSON parsing error: {}", label, parseError.getMessage());
            return NF.objectNode();
        }
    }

    private static String messageOf(JsonNode parsed) {
        JsonNode m = get(parsed, "message");
        if (!truthy(m)) return null;
        return m.isTextual() ? m.textValue() : m.toString();
    }

    private static boolean nextQuestion(JsonNode parsed) {
        JsonNode n = get(parsed, "nextQuestion");
        return !(n != null && n.isBoolean() && !n.booleanValue());
    }

    // ───────────────────────────────────────────────────────────── Generic helpers

    private AiSessionStore.Session requireSession(String sessionId, Long userId) {
        return sessions.find(sessionId)
                .filter(s -> s.getUserId() != null && s.getUserId().equals(userId))
                .orElseThrow(() -> new AiException(404, "Session not found"));
    }

    private static String conversationHistory(AiSessionStore.Session session) {
        return session.history().stream()
                .map(m -> ("system".equals(m.role()) ? "System" : "user".equals(m.role()) ? "User" : "Assistant") + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    private static String chatHistory(AiSessionStore.Session session) {
        return session.history().stream()
                .map(m -> ("user".equals(m.role()) ? "User" : "Assistant") + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    private String json(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String pretty(JsonNode node) {
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode parseJsonParam(String raw, JsonNode onError) {
        if (raw == null) return null;
        try {
            return mapper.readTree(raw);
        } catch (JsonProcessingException e) {
            return onError;
        }
    }

    private static JsonNode get(JsonNode node, String name) {
        if (node == null || !node.isObject()) return null;
        return node.get(name);
    }

    private static void setIfPresent(ObjectNode target, String name, JsonNode value) {
        if (value != null) target.set(name, value);
    }

    private static JsonNode firstTruthy(JsonNode a, JsonNode b) {
        return truthy(a) ? a : truthy(b) ? b : null;
    }

    private static JsonNode arrayOrEmpty(JsonNode n) {
        return n != null && n.isArray() ? n : NF.arrayNode();
    }

    private static boolean nonEmptyArray(JsonNode n) {
        return n != null && n.isArray() && !n.isEmpty();
    }

    private static String textOrNull(JsonNode n) {
        return n != null && n.isTextual() ? n.textValue() : null;
    }

    /** JavaScript truthiness. */
    private static boolean truthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isBoolean()) return n.booleanValue();
        if (n.isNumber()) return n.doubleValue() != 0 && !Double.isNaN(n.doubleValue());
        if (n.isTextual()) return !n.textValue().isEmpty();
        return true;
    }

    /** Template-literal style string conversion (undefined -> "undefined"). */
    private static String str(JsonNode n) {
        if (n == null || n.isMissingNode()) return "undefined";
        if (n.isNull()) return "null";
        if (n.isTextual()) return n.textValue();
        if (n.isContainerNode()) return jsToString(n);
        return n.asText();
    }

    /** JavaScript String(value). */
    private static String jsToString(JsonNode n) {
        if (n == null || n.isMissingNode()) return "undefined";
        if (n.isNull()) return "null";
        if (n.isTextual()) return n.textValue();
        if (n.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode e : n) parts.add(e.isNull() ? "" : jsToString(e));
            return String.join(",", parts);
        }
        if (n.isObject()) return "[object Object]";
        return n.asText();
    }

    /** JavaScript Number(value) rendered as a string. */
    private static String jsNumber(JsonNode n) {
        if (n.isNull()) return "0";
        if (n.isBoolean()) return n.booleanValue() ? "1" : "0";
        if (n.isIntegralNumber()) return String.valueOf(n.longValue());
        if (n.isNumber()) return renderDouble(n.doubleValue());
        if (n.isTextual()) {
            String t = n.textValue().strip();
            if (t.isEmpty()) return "0";
            try {
                return renderDouble(Double.parseDouble(t));
            } catch (NumberFormatException e) {
                return "NaN";
            }
        }
        return "NaN";
    }

    private static String renderDouble(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (d == Math.rint(d) && !Double.isInfinite(d)) return String.valueOf((long) d);
        return String.valueOf(d);
    }

    /** JavaScript parseInt(value, 10) rendered as a string. */
    private static String parseInt(String value) {
        if (value == null) return "NaN";
        Matcher m = LEADING_INT.matcher(value);
        return m.find() ? String.valueOf(Long.parseLong(m.group(1).replace("+", ""))) : "NaN";
    }
}
