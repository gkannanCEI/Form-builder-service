package com.formbuilder.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.ai.ChatModelClient.ToolCall;
import com.formbuilder.service.FieldTypes;
import com.formbuilder.vector.VectorStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Function-calling tool definitions for form building actions plus the knowledge base search tool
 * (services/formTools.js). Each tool call is converted into a client action object
 * (<code>{ type: toolName, ...args }</code>) that the form builder applies.
 */
@Component
public class FormTools {

    public static final String KB_SEARCH_TOOL_NAME = "search_knowledge_base";
    public static final String SCHEMA_ERROR = "Received tool input did not match expected schema";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final List<String> OPERATORS = List.of("equals", "not_equals", "contains", "greater_than",
            "less_than", "between", "not_between", "regex", "is_empty", "is_not_empty");

    private record ToolDef(String name, ObjectNode declaration, List<String> required) {
    }

    private static final List<ToolDef> ALL_FORM_TOOLS = buildFormTools();
    private static final ToolDef KB_SEARCH_TOOL = buildKbTool();

    private final VectorStore vectorStore;

    public FormTools(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    // ── Schema helpers ────────────────────────────────────────────────────────────────────────────

    private static ObjectNode prop(String type, String description) {
        ObjectNode n = NF.objectNode();
        n.put("type", type);
        n.put("description", description);
        return n;
    }

    private static ObjectNode string(String description) {
        return prop("string", description);
    }

    private static ObjectNode bool(String description) {
        return prop("boolean", description);
    }

    private static ObjectNode integer(String description) {
        return prop("integer", description);
    }

    private static ObjectNode number(String description) {
        return prop("number", description);
    }

    private static ObjectNode enumOf(List<String> values, String description) {
        ObjectNode n = string(description);
        ArrayNode e = n.putArray("enum");
        values.forEach(e::add);
        return n;
    }

    private static ObjectNode array(ObjectNode items, String description) {
        ObjectNode n = prop("array", description);
        n.set("items", items);
        return n;
    }

    private static ObjectNode object(Map<String, ObjectNode> props, List<String> required) {
        ObjectNode n = NF.objectNode();
        n.put("type", "object");
        ObjectNode p = n.putObject("properties");
        props.forEach(p::set);
        if (!required.isEmpty()) {
            ArrayNode r = n.putArray("required");
            required.forEach(r::add);
        }
        return n;
    }

    private static Map<String, ObjectNode> props(Object... kv) {
        Map<String, ObjectNode> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (ObjectNode) kv[i + 1]);
        }
        return m;
    }

    private static ToolDef tool(String name, String description, Map<String, ObjectNode> props, String... required) {
        ObjectNode decl = NF.objectNode();
        decl.put("name", name);
        decl.put("description", description);
        decl.set("parameters", object(props, List.of(required)));
        return new ToolDef(name, decl, List.of(required));
    }

    private static List<ToolDef> buildFormTools() {
        ObjectNode fieldType = enumOf(FieldTypes.ALL, "The type of input field");
        ObjectNode newFieldType = enumOf(FieldTypes.ALL, "New field type");

        List<ToolDef> tools = new ArrayList<>();
        tools.add(tool("add_field",
                "Add a new field to a form section. Use this whenever the user asks to add a field, question, or input.",
                props("label", string("The display label for the field, e.g. \"Full Name\""),
                        "fieldType", fieldType,
                        "required", bool("Whether the field is required"),
                        "sectionIndex", integer("Zero-based index of the target section"),
                        "options", array(string("An option"), "Options list for select/radio/checkbox fields"),
                        "isSupplement", bool("Whether the field is a supplemental/supplementary question. Set to true if the user requests it to be under a supplement/supplementary section or part, or asks to mark it as a supplement question.")),
                "label", "fieldType"));
        tools.add(tool("add_section", "Add a new section (group of fields) to the form.",
                props("title", string("Title of the new section")), "title"));
        tools.add(tool("remove_field",
                "Remove an existing field from a section. Use the exact field label as fieldId.",
                props("fieldId", string("Exact label of the field to remove, e.g. \"Full Name\""),
                        "sectionIndex", integer("Section index where the field lives — omit to search all sections")),
                "fieldId"));
        tools.add(tool("remove_section",
                "Remove an entire section and all its fields from the form. Cannot remove the last remaining section.",
                props("sectionIndex", integer("Zero-based index of the section to remove")), "sectionIndex"));
        tools.add(tool("update_field_options",
                "Set or replace the options list for a select, radio, or checkbox field. Use the exact field label as fieldId.",
                props("fieldId", string("Exact label of the field to update, e.g. \"Country\""),
                        "options", array(string("An option"), "New options list")),
                "fieldId", "options"));
        tools.add(tool("update_field",
                "Update properties of an existing field (label, type, required, options, or a pre-filled value). Use the exact field label as fieldId.",
                props("fieldId", string("Exact current label of the field to update"),
                        "sectionIndex", integer("Section index where the field lives"),
                        "label", string("New label for the field"),
                        "fieldType", newFieldType,
                        "required", bool("New required flag"),
                        "options", array(string("An option"), "New options list"),
                        "value", string("Pre-filled default value (used when filling from a document)"),
                        "isSupplement", bool("Whether the field is a supplemental/supplementary question. Set to true if the user asks to categorize or mark it as a supplement/supplementary question/field, or false to move it to standard fields.")),
                "fieldId"));
        tools.add(tool("update_section_title", "Rename an existing section.",
                props("sectionIndex", integer("Zero-based index of the section to rename"),
                        "title", string("New section title")),
                "sectionIndex", "title"));
        tools.add(tool("update_title", "Update the overall form title.",
                props("title", string("New form title")), "title"));
        tools.add(tool("update_description", "Update the overall form description.",
                props("description", string("New form description")), "description"));
        tools.add(tool("set_field_validation",
                "Set or update field-level validation constraints on an existing field (min/max length, numeric range, date range, regex pattern). Use the exact field label as fieldId.",
                props("fieldId", string("Exact label of the field to update, e.g. \"Email\""),
                        "sectionIndex", integer("Section index where the field lives"),
                        "minLength", integer("Minimum character length (text fields)"),
                        "maxLength", integer("Maximum character length (text fields)"),
                        "min", number("Minimum numeric value (number fields)"),
                        "max", number("Maximum numeric value (number fields)"),
                        "minDate", string("Earliest allowed date as YYYY-MM-DD, or \"today\""),
                        "maxDate", string("Latest allowed date as YYYY-MM-DD, or \"today\""),
                        "minTime", string("Earliest allowed time as HH:MM"),
                        "maxTime", string("Latest allowed time as HH:MM"),
                        "minDateTime", string("Earliest allowed date-time as YYYY-MM-DDTHH:MM"),
                        "maxDateTime", string("Latest allowed date-time as YYYY-MM-DDTHH:MM"),
                        "minMonth", string("Earliest allowed month as YYYY-MM"),
                        "maxMonth", string("Latest allowed month as YYYY-MM"),
                        "minYear", number("Earliest allowed year (4 digits)"),
                        "maxYear", number("Latest allowed year (4 digits)"),
                        "startRequired", bool("Whether the start date in a range is required"),
                        "endRequired", bool("Whether the end date in a range is required"),
                        "regex", string("Regex pattern the value must match"),
                        "message", string("Custom error message shown when validation fails")),
                "fieldId"));
        tools.add(tool("add_process_rule",
                "Add a process-level (submission-gating) validation rule. These run at final submission. Use \"error\" severity to hard-block, \"warning\" to allow override with a manager code.",
                props("field", string("Exact field label the rule evaluates"),
                        "operator", enumOf(OPERATORS, "Comparison operator"),
                        "value", string("Value to compare against (leave empty for is_empty/is_not_empty)"),
                        "value2", string("Upper bound for between/not_between operators"),
                        "message", string("Error message shown to the user when this rule fails"),
                        "severity", enumOf(List.of("error", "warning"),
                                "\"error\" hard-blocks submission; \"warning\" can be overridden with a manager code")),
                "field", "operator", "message"));
        ObjectNode condition = object(props("field", string("Exact field label"),
                "operator", enumOf(OPERATORS, "Comparison operator"),
                "value", string("Value to compare against"),
                "value2", string("Upper bound for between/not_between operators")),
                List.of("field", "operator"));
        tools.add(tool("add_page_rule",
                "Add a page-level (cross-field) validation rule to a section. These are enforced before the user can advance to the next section.",
                props("sectionIndex", integer("Zero-based index of the section to add the rule to"),
                        "conditions", array(condition, "One or more conditions for this rule"),
                        "logic", enumOf(List.of("AND", "OR"), "Whether ALL (AND) or ANY (OR) conditions must pass"),
                        "message", string("Error message shown when the rule fails")),
                "conditions", "message"));
        tools.add(tool("add_override_code",
                "Add a manager override code that satisfies a specific warning-severity process rule.",
                props("ruleId", string("The id of the warning-severity process rule this code overrides"),
                        "code", string("The override code string, e.g. \"MGR-2024\"")),
                "ruleId", "code"));
        return List.copyOf(tools);
    }

    private static ToolDef buildKbTool() {
        return tool(KB_SEARCH_TOOL_NAME,
                "Search the user's knowledge base for information to help fill form fields. Use this when you need specific information about the user (name, email, address, company details, etc.) that might be stored in their knowledge base. Call this tool with relevant search queries for each field you need to fill.",
                props("query", string("The search query - be specific about what information you need (e.g., \"user full name\", \"email address\", \"company name\", \"phone number\")"),
                        "limit", integer("Maximum number of results to return (1-10, default 5)")),
                "query");
    }

    // ── Public API ────────────────────────────────────────────────────────────────────────────────

    /** Function declarations of all form-building tools (ALL_FORM_TOOLS), in source order. */
    public List<ObjectNode> allFormTools() {
        return ALL_FORM_TOOLS.stream().map(t -> t.declaration().deepCopy()).collect(Collectors.toList());
    }

    /** Function declaration of the knowledge base search tool (KB_SEARCH_TOOL). */
    public List<ObjectNode> kbSearchTool() {
        return List.of(KB_SEARCH_TOOL.declaration().deepCopy());
    }

    /**
     * Converts model tool calls into the client action objects <code>{ type: name, ...args }</code>.
     * Unknown tools are skipped; a call missing a required argument fails like a schema violation.
     */
    public List<ObjectNode> executeToolCalls(List<ToolCall> toolCalls) {
        List<ObjectNode> actions = new ArrayList<>();
        if (toolCalls == null) return actions;
        for (ToolCall call : toolCalls) {
            ToolDef def = ALL_FORM_TOOLS.stream().filter(t -> t.name().equals(call.name())).findFirst().orElse(null);
            if (def == null) continue;
            JsonNode args = call.args();
            if (args == null || args.isNull() || args.isMissingNode()) {
                args = NF.objectNode();
            }
            if (!args.isObject()) {
                throw new IllegalArgumentException(SCHEMA_ERROR);
            }
            for (String required : def.required()) {
                JsonNode v = args.get(required);
                if (v == null || v.isNull()) {
                    throw new IllegalArgumentException(SCHEMA_ERROR + ": missing \"" + required + "\" for " + def.name());
                }
            }
            ObjectNode action = NF.objectNode();
            action.put("type", call.name());
            action.setAll((ObjectNode) args.deepCopy());
            actions.add(action);
        }
        return actions;
    }

    /**
     * Executes the search_knowledge_base tool for the user and returns the text handed back to the model.
     * Never throws: failures are reported as text, like the source tool.
     */
    public String searchKnowledgeBase(JsonNode args, Long userId) {
        try {
            JsonNode query = args == null ? null : args.get("query");
            if (query == null || !query.isTextual()) {
                throw new IllegalArgumentException(SCHEMA_ERROR);
            }
            int limit = 5;
            JsonNode limitNode = args.get("limit");
            if (limitNode != null && !limitNode.isNull()) {
                if (!limitNode.isIntegralNumber() || limitNode.intValue() < 1 || limitNode.intValue() > 10) {
                    throw new IllegalArgumentException(SCHEMA_ERROR);
                }
                limit = limitNode.intValue();
            }
            if (userId == null) {
                return "Error: User ID not provided for knowledge base search.";
            }
            List<VectorStore.SearchHit> results = vectorStore.search(query.textValue(), userId, limit);
            if (results.isEmpty()) {
                return "No relevant information found in knowledge base for query: \"" + query.textValue() + "\"";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < results.size(); i++) {
                if (i > 0) sb.append("\n\n");
                sb.append("Result ").append(i + 1).append(": ").append(results.get(i).content());
            }
            return "Found " + results.size() + " relevant item(s) in knowledge base:\n\n" + sb;
        } catch (Exception e) {
            return "Error searching knowledge base: " + e.getMessage();
        }
    }
}
