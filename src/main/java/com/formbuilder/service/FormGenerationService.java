package com.formbuilder.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Centralized, framework-agnostic logic for the "Form Builder Assistant": intent classification,
 * resilient JSON parsing, form normalisation and conversion into client actions. All of the
 * parsing / validation / normalisation logic is pure so it is unit-testable without a live model.
 */
@Service
public class FormGenerationService {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern EMBEDDED_OBJECT = Pattern.compile("\\{.*\\}", Pattern.DOTALL);

    public static final List<String> FIELD_TYPES = FieldTypes.ALL;
    public static final List<String> VALID_INTENTS = FieldTypes.VALID_INTENTS;

    /** Abstraction over a chat model. The content is either a text node or an array of content parts. */
    @FunctionalInterface
    public interface ModelInvoker {
        String invoke(JsonNode messageContent);
    }

    public record DocImage(String mimetype, String base64, String name) {
    }

    public record NormalizedField(String label, String type, boolean required, boolean isSupplement,
                                  List<String> options) {
    }

    public record NormalizedSection(String title, List<NormalizedField> fields) {
    }

    public record NormalizedForm(String title, String description, List<NormalizedSection> sections) {
    }

    public record AssistantResponse(String intent, String reply, List<ObjectNode> actions, String title,
                                    String description) {
    }

    /** Parameters for {@link #buildAssistantPrompt(PromptParams)}. */
    public record PromptParams(String mode, int imageCount, String docText, String formTitle,
                               String formStructureSummary, String kbContext, String historyText) {
        public PromptParams {
            if (mode == null) mode = "text";
            if (docText == null) docText = "";
            if (formTitle == null) formTitle = "Untitled";
            if (formStructureSummary == null) formStructureSummary = "No sections yet.";
            if (kbContext == null) kbContext = "";
            if (historyText == null) historyText = "";
        }
    }

    /** Parameters for {@link #generateAssistantResponse(GenerateParams)}. */
    public record GenerateParams(ModelInvoker model, String mode, String userInput, List<DocImage> docImages,
                                 String docText, String formTitle, JsonNode existingSections, String kbContext,
                                 String historyText) {
        public GenerateParams {
            if (mode == null) mode = "text";
            if (docImages == null) docImages = List.of();
            if (docText == null) docText = "";
            if (formTitle == null) formTitle = "Untitled";
            if (kbContext == null) kbContext = "";
            if (historyText == null) historyText = "";
        }
    }

    // ─── Prompt ────────────────────────────────────────────────────────────────────────────────────

    /** Builds the single centralized system prompt used for both text and document/image turns. */
    public String buildAssistantPrompt(PromptParams p) {
        boolean isDocument = "document".equals(p.mode());

        String groupingRule = isDocument && p.imageCount() > 1
                ? "Multiple images (" + p.imageCount() + ") were provided. Treat EACH image as EXACTLY ONE section, in the same order the images were given, titled from that image's visible content (e.g. a mockup screen name, a heading visible in the image, or \"Section 1\"/\"Section 2\" if no clear title is visible). Extract every field/question visible within an image into that image's own section. NEVER merge two images into one section and NEVER split one image's fields across multiple sections."
                : "Group related fields into themed sections (e.g. \"Personal Information\", \"Contact Details\", \"Employment History\"). Never create a section for a single unrelated question — merge it into the most relevant existing/new section by theme.";

        StringBuilder sb = new StringBuilder();
        sb.append("You are the \"Form Builder Assistant\" embedded in a form-building product. A user is chatting with you")
                .append(isDocument ? " and has attached a document/image" : "")
                .append(". On every turn you MUST first classify the user's intent, then respond in the exact JSON contract below. Return ONLY valid JSON — no markdown fences, no commentary before or after it.\n\n");
        sb.append("INTENT CLASSIFICATION (choose exactly one):\n");
        sb.append("- \"chat\": The message is a greeting, small talk, thanks, a question about the tool, or anything that is NOT a request to create/rebuild/edit a form (e.g. \"Hi\", \"hello\", \"thanks!\", \"what can you do?\", \"how do I export this?\"). For this intent, do NOT invent any sections or fields — respond only with a natural, friendly reply.\n");
        sb.append("- \"build_form\": The user wants a form built or entirely rebuilt from a prompt")
                .append(isDocument ? " or the attached document/image(s)" : "")
                .append(" — including vague requests like \"make me a job application form\" or \"create a form for this\". Produce the FULL form structure.\n");
        sb.append("- \"edit_form\": The user wants a targeted change to the EXISTING form shown below (add/remove one field or section, add a validation rule, add a submission/page rule, register an override code, rename something, fill in a specific field's value, etc.) rather than a full rebuild. For this intent, do NOT produce a sections array — just classify it; a separate specialized process will perform the edit.\n\n");
        sb.append("CURRENT FORM STATE (for classification context only):\n");
        sb.append("Form title: \"").append(p.formTitle()).append("\"\n");
        sb.append("Sections and fields:\n");
        sb.append(p.formStructureSummary()).append('\n');
        sb.append(p.kbContext()).append('\n');
        sb.append(p.historyText().isEmpty() ? "" : "\nConversation so far:\n" + p.historyText()).append("\n\n");
        sb.append("CRITICAL GROUPING RULES for \"build_form\" (follow strictly — these determine form quality):\n");
        sb.append("1. Always generate the form structure in strict JSON with title, description, and sections.\n");
        sb.append("2. For every request, infer the most appropriate sections and fields for that request — group related questions into the SAME section.\n");
        sb.append("3. Avoid empty or duplicate sections. Never repeat the same section theme twice under different wording — merge instead.\n");
        sb.append("4. Ensure every section contains at least one meaningful field; a section with zero fields must not be produced.\n");
        sb.append("5. ").append(groupingRule).append('\n');
        sb.append("6. For vague or short prompts, infer the most common, standard sections and fields an expert would include for that form type (prefer 3-6 sections with several related fields each over many single-field sections).\n");
        sb.append("7. ").append(isDocument
                ? "Extract fields from the visible document/image content and preserve the same order they appear in the source material."
                : "Order sections in a logical flow (e.g. personal info first, contact details next, then form-specific details, consent/submission last).").append('\n');
        sb.append("8. Infer sensible field types from context (see allowed list below) and mark obviously mandatory fields as required.\n");
        sb.append("9. If any question or field belongs under a supplement/supplementary subsection, or is explicitly flagged as a supplement question, mark its \"isSupplement\" property as true (otherwise false or omit it).\n");
        if (isDocument && !p.docText().isEmpty()) {
            sb.append("\n--- DOCUMENT TEXT CONTENT ---\n").append(p.docText()).append("\n--- END ---\n");
        }
        sb.append("\nAllowed field \"type\" values: ").append(String.join("|", FIELD_TYPES)).append("\n\n");
        sb.append("Respond in EXACTLY ONE of these JSON shapes depending on the classified intent:\n\n");
        sb.append("For \"chat\":\n");
        sb.append("{ \"intent\": \"chat\", \"reply\": \"Your natural-language reply here.\" }\n\n");
        sb.append("For \"build_form\":\n");
        sb.append("{\n  \"intent\": \"build_form\",\n  \"reply\": \"One short sentence confirming what you built.\",\n  \"title\": \"Form Title\",\n  \"description\": \"One-sentence form description\",\n  \"sections\": [\n    { \"title\": \"Section Title\", \"fields\": [ { \"label\": \"Field Label\", \"type\": \"text\", \"required\": true, \"isSupplement\": false, \"options\": [] } ] }\n  ]\n}\n\n");
        sb.append("For \"edit_form\":\n");
        sb.append("{ \"intent\": \"edit_form\", \"reply\": \"Acknowledging the edit request (a specialized process will perform it).\" }");
        return sb.toString();
    }

    // ─── Parsing ────────────────────────────────────────────────────────────────────────────────────

    private static JsonNode readStrict(String content) throws JsonProcessingException {
        JsonNode node = MAPPER.readTree(content);
        if (node == null || node.isMissingNode()) {
            throw new IllegalArgumentException("Empty JSON content");
        }
        return node;
    }

    /**
     * Parses a model's raw text response into JSON, tolerating markdown code fences and
     * leading/trailing prose.
     *
     * @throws IllegalArgumentException if no parsable JSON object can be found
     */
    public JsonNode parseModelJson(String rawContent) {
        String content = rawContent == null ? "" : rawContent.strip();
        if (content.startsWith("```json")) {
            content = content.replaceFirst("^```json", "").replaceFirst("```$", "").strip();
        } else if (content.startsWith("```")) {
            content = content.replaceFirst("^```", "").replaceFirst("```$", "").strip();
        }

        try {
            return readStrict(content);
        } catch (JsonProcessingException | IllegalArgumentException primary) {
            Matcher m = EMBEDDED_OBJECT.matcher(content);
            if (!m.find()) {
                throw new IllegalArgumentException("AI did not return a parsable JSON object.");
            }
            try {
                return readStrict(m.group());
            } catch (JsonProcessingException | IllegalArgumentException secondary) {
                throw new IllegalArgumentException("AI did not return a parsable JSON object.", secondary);
            }
        }
    }

    private static boolean hasSections(JsonNode parsed) {
        JsonNode s = parsed == null ? null : parsed.get("sections");
        return s != null && s.isArray() && !s.isEmpty();
    }

    /**
     * Defensively validates/repairs the classified intent of a parsed model response.
     */
    public String validateClassification(JsonNode parsed) {
        JsonNode intentNode = parsed == null ? null : parsed.get("intent");
        String declared = intentNode != null && intentNode.isTextual()
                ? intentNode.textValue().strip().toLowerCase(Locale.ROOT) : "";
        boolean sections = hasSections(parsed);

        if (VALID_INTENTS.contains(declared)) {
            if ("chat".equals(declared) && sections) return "build_form";
            return declared;
        }
        return sections ? "build_form" : "chat";
    }

    // ─── Normalisation ─────────────────────────────────────────────────────────────────────────

    private static String textOrEmpty(JsonNode node, String name) {
        JsonNode n = node == null ? null : node.get(name);
        return n != null && n.isTextual() ? n.textValue().strip() : "";
    }

    /**
     * Normalizes a raw AI-generated form structure: trims/defaults strings, drops invalid fields,
     * merges sections sharing the same title (case-insensitive), de-duplicates fields within a
     * merged section and removes sections left without valid fields.
     */
    public NormalizedForm normalizeGeneratedForm(JsonNode raw) {
        String title = textOrEmpty(raw, "title");
        String description = textOrEmpty(raw, "description");
        JsonNode rawSections = raw == null ? null : raw.get("sections");

        List<String> titles = new ArrayList<>();
        List<List<NormalizedField>> fieldLists = new ArrayList<>();
        Map<String, Integer> titleIndexMap = new HashMap<>();

        if (rawSections != null && rawSections.isArray()) {
            for (JsonNode s : rawSections) {
                String t = s != null && s.isObject() && s.get("title") != null && s.get("title").isTextual()
                        ? s.get("title").textValue().strip() : "";
                String sectionTitle = t.isEmpty() ? "General Information" : t;
                String key = sectionTitle.toLowerCase(Locale.ROOT);
                JsonNode fields = s != null && s.isObject() ? s.get("fields") : null;

                List<NormalizedField> normalized = new ArrayList<>();
                if (fields != null && fields.isArray()) {
                    for (JsonNode f : fields) {
                        if (f == null || !f.isObject()) continue;
                        JsonNode label = f.get("label");
                        if (label == null || !label.isTextual() || label.textValue().strip().isEmpty()) continue;
                        JsonNode typeNode = f.get("type");
                        String type = typeNode != null && typeNode.isTextual() && FieldTypes.isValid(typeNode.textValue().strip())
                                ? typeNode.textValue().strip() : "text";
                        List<String> options = new ArrayList<>();
                        JsonNode opts = f.get("options");
                        if (opts != null && opts.isArray()) {
                            for (JsonNode o : opts) {
                                if (o.isTextual() && !o.textValue().strip().isEmpty()) options.add(o.textValue());
                            }
                        }
                        normalized.add(new NormalizedField(label.textValue().strip(), type,
                                RuleEngine.isTruthy(f.get("required")), RuleEngine.isTruthy(f.get("isSupplement")),
                                options));
                    }
                }

                if (normalized.isEmpty()) continue;

                Integer existingIdx = titleIndexMap.get(key);
                if (existingIdx != null) {
                    List<NormalizedField> existing = fieldLists.get(existingIdx);
                    Set<String> labels = new HashSet<>();
                    existing.forEach(f -> labels.add(f.label().toLowerCase(Locale.ROOT)));
                    for (NormalizedField f : normalized) {
                        if (labels.add(f.label().toLowerCase(Locale.ROOT))) existing.add(f);
                    }
                } else {
                    titleIndexMap.put(key, titles.size());
                    titles.add(sectionTitle);
                    fieldLists.add(new ArrayList<>(normalized));
                }
            }
        }

        List<NormalizedSection> merged = new ArrayList<>();
        for (int i = 0; i < titles.size(); i++) {
            merged.add(new NormalizedSection(titles.get(i), List.copyOf(fieldLists.get(i))));
        }
        return new NormalizedForm(title, description, merged);
    }

    // ─── Actions ──────────────────────────────────────────────────────────────────────────

    /**
     * Converts a normalized structure into the ordered add_section / add_field (and update_title /
     * update_description) actions the client applies. Reuses pre-existing empty placeholder sections
     * via update_section_title instead of appending redundant sections.
     */
    public List<ObjectNode> structureToActions(NormalizedForm form, JsonNode existingSections) {
        List<ObjectNode> actions = new ArrayList<>();

        if (form.title() != null && !form.title().isEmpty()) {
            ObjectNode a = NF.objectNode();
            a.put("type", "update_title");
            a.put("title", form.title());
            actions.add(a);
        }
        if (form.description() != null && !form.description().isEmpty()) {
            ObjectNode a = NF.objectNode();
            a.put("type", "update_description");
            a.put("description", form.description());
            actions.add(a);
        }

        boolean allExistingAreEmpty = false;
        int existingCount = 0;
        if (existingSections != null && existingSections.isArray() && !existingSections.isEmpty()) {
            existingCount = existingSections.size();
            allExistingAreEmpty = true;
            for (JsonNode s : existingSections) {
                JsonNode f = s == null ? null : s.get("fields");
                if (f != null && f.isArray() && !f.isEmpty()) {
                    allExistingAreEmpty = false;
                    break;
                }
                if (f != null && !f.isArray() && RuleEngine.isTruthy(f)) {
                    allExistingAreEmpty = false;
                    break;
                }
            }
        }
        int reusable = allExistingAreEmpty ? existingCount : 0;

        for (int idx = 0; idx < form.sections().size(); idx++) {
            NormalizedSection section = form.sections().get(idx);
            ObjectNode sa = NF.objectNode();
            if (idx < reusable) {
                sa.put("type", "update_section_title");
                sa.put("sectionIndex", idx);
                sa.put("title", section.title());
            } else {
                sa.put("type", "add_section");
                sa.put("title", section.title());
            }
            actions.add(sa);

            for (NormalizedField field : section.fields()) {
                ObjectNode fa = NF.objectNode();
                fa.put("type", "add_field");
                fa.put("sectionIndex", idx);
                fa.put("label", field.label());
                fa.put("fieldType", field.type());
                fa.put("required", field.required());
                ArrayNode options = fa.putArray("options");
                field.options().forEach(options::add);
                fa.put("isSupplement", field.isSupplement());
                actions.add(fa);
            }
        }
        return actions;
    }

    // ─── Summary ───────────────────────────────────────────────────────────────────────────

    private static boolean nonEmptyContainer(JsonNode n) {
        if (n == null || n.isNull()) return false;
        if (n.isContainerNode()) return !n.isEmpty();
        if (n.isTextual()) return !n.textValue().isEmpty();
        return false;
    }

    /** Serializes a form's sections/fields into a compact JSON summary string used as prompt context. */
    public String summarizeFormStructure(JsonNode sections) {
        if (sections == null || !sections.isArray() || sections.isEmpty()) return "No sections yet.";
        ArrayNode out = NF.arrayNode();
        int sIdx = 0;
        for (JsonNode s : sections) {
            ObjectNode so = NF.objectNode();
            so.put("sectionIndex", sIdx++);
            so.set("title", s.get("title") == null ? NF.nullNode() : s.get("title"));
            ArrayNode fields = so.putArray("fields");
            JsonNode rawFields = s.get("fields");
            if (rawFields != null && rawFields.isArray()) {
                for (JsonNode f : rawFields) {
                    ObjectNode fo = NF.objectNode();
                    if (f.has("label")) fo.set("label", f.get("label"));
                    if (f.has("type")) fo.set("type", f.get("type"));
                    if (f.has("required")) fo.set("required", f.get("required"));
                    fo.put("isSupplement", RuleEngine.isTruthy(f.get("isSupplement")));
                    JsonNode validation = f.get("validation");
                    if (validation != null && validation.isObject() && !validation.isEmpty()) {
                        fo.set("validation", validation);
                    }
                    JsonNode options = f.get("options");
                    if (nonEmptyContainer(options)) fo.set("options", options);
                    fields.add(fo);
                }
            }
            JsonNode pageRules = s.get("pageRules");
            if (nonEmptyContainer(pageRules)) so.set("pageRules", pageRules);
            out.add(so);
        }
        try {
            // JSON.stringify(value, null, 2) style: "key": value
            com.fasterxml.jackson.core.util.DefaultPrettyPrinter printer =
                    new com.fasterxml.jackson.core.util.DefaultPrettyPrinter()
                            .withSeparators(com.fasterxml.jackson.core.util.Separators.createDefaultInstance()
                                    .withObjectFieldValueSpacing(
                                            com.fasterxml.jackson.core.util.Separators.Spacing.AFTER));
            com.fasterxml.jackson.core.util.DefaultIndenter indenter =
                    new com.fasterxml.jackson.core.util.DefaultIndenter("  ", "\n");
            printer.indentObjectsWith(indenter);
            printer.indentArraysWith(indenter);
            return MAPPER.writer(printer).writeValueAsString(out);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ─── Entry point ──────────────────────────────────────────────────────────────────

    /**
     * Classifies the user's intent and, for build_form, generates a normalized structure converted
     * into client-ready actions. For chat / edit_form no form mutation is produced.
     *
     * @throws IllegalArgumentException if the model is missing or its response cannot be parsed
     */
    public AssistantResponse generateAssistantResponse(GenerateParams p) {
        if (p.model() == null) {
            throw new IllegalArgumentException("generateAssistantResponse requires a model with an invoke() method.");
        }

        String systemPromptText = buildAssistantPrompt(new PromptParams(p.mode(), p.docImages().size(), p.docText(),
                p.formTitle(), summarizeFormStructure(p.existingSections()), p.kbContext(), p.historyText()));

        String instructionText = systemPromptText + "\n\nUser's message: \"" + p.userInput()
                + "\"\n\nClassify the intent and respond now, following the JSON contract exactly.";

        JsonNode content;
        if (!p.docImages().isEmpty()) {
            ArrayNode parts = NF.arrayNode();
            ObjectNode textPart = parts.addObject();
            textPart.put("type", "text");
            textPart.put("text", instructionText);
            for (DocImage img : p.docImages()) {
                ObjectNode imgPart = parts.addObject();
                imgPart.put("type", "image_url");
                imgPart.putObject("image_url").put("url", "data:" + img.mimetype() + ";base64," + img.base64());
            }
            content = parts;
        } else {
            content = NF.textNode(instructionText);
        }

        String response = p.model().invoke(content);

        JsonNode rawParsed = parseModelJson(response);
        String intent = validateClassification(rawParsed);
        JsonNode replyNode = rawParsed.get("reply");
        String reply = replyNode != null && replyNode.isTextual() && !replyNode.textValue().strip().isEmpty()
                ? replyNode.textValue().strip() : "";

        if (!"build_form".equals(intent)) {
            return new AssistantResponse(intent, reply, List.of(), "", "");
        }

        NormalizedForm normalized = normalizeGeneratedForm(rawParsed);
        List<ObjectNode> actions = structureToActions(normalized, p.existingSections());
        return new AssistantResponse(intent,
                reply.isEmpty()
                        ? "I've built out \"" + (normalized.title().isEmpty() ? "your form" : normalized.title()) + "\"."
                        : reply,
                actions, normalized.title(), normalized.description());
    }
}
