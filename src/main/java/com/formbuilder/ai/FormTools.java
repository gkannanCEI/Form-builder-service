package com.formbuilder.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.ai.ChatModelClient.ToolCall;
import com.formbuilder.ai.ChatModelClient.ToolSpec;
import com.formbuilder.service.FieldTypes;
import com.formbuilder.vector.VectorStore;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Tool definitions for form-building actions and knowledge-base search (services/formTools.js).
 * The tools are bound to the chat model through function calling; every tool call is converted
 * into an action object (<code>{ type: toolName, ...args }</code>) that the client applies.
 */
public final class FormTools {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    public static final String KB_SEARCH_TOOL_NAME = "search_knowledge_base";

    private static final List<String> OPERATORS = List.of("equals", "not_equals", "contains", "greater_than",
            "less_than", "between", "not_between", "regex", "is_empty", "is_not_empty");

    private FormTools() {
    }

    // ── schema helpers ────────────────────────────────────────────────────────

    private static ObjectNode str(String description) {
        ObjectNode n = NF.objectNode();
        n.put("type", "string");
        n.put("description", description);
        return n;
    }

    private static ObjectNode strEnum(String description, List<String> values) {
        ObjectNode n = str(description);
        ArrayNode e = n.putArray("enum");
        values.forEach(e::add);
        return n;
    }

    private static ObjectNode integer(String description, int min) {
        ObjectNode n = NF.objectNode();
        n.put("type", "integer");
        n.put("minimum", min);
        n.put("description", description);
        return n;
    }

    private static ObjectNode number(String description) {
        ObjectNode n = NF.objectNode();
        n.put("type", "number");
        n.put("description", description);
        return n;
    }

    private static ObjectNode bool(String description) {
        ObjectNode n = NF.objectNode();
        n.put("type", "boolean");
        n.put("description", description);
        return n;
    }

    private static ObjectNode strArray(String description) {
        ObjectNode n = NF.objectNode();
        n.put("type", "array");
        n.put("description", description);
        n.set("items", NF.objectNode().put("type", "string"));
        return n;
    }

    /** Fluent builder for an object schema; <code>req</code> properties have no default / are not optional. */
    private static final class Obj {
        private final ObjectNode props = NF.objectNode();
        private final ArrayNode required = NF.arrayNode();

        Obj req(String name, ObjectNode schema) {
            props.set(name, schema);
            required.add(name);
            return this;
        }

        Obj opt(String name, ObjectNode schema) {
            props.set(name, schema);
            return this;
        }

        ObjectNode build() {
            ObjectNode o = NF.objectNode();
            o.put("type", "object");
            o.set("properties", props);
            if (!required.isEmpty()) {
                o.set("required", required);
            }
            return o;
        }
    }

    private static ToolSpec tool(String name, String description, Obj schema) {
        return new ToolSpec(name, description, schema.build());
    }

    private static ObjectNode condition() {
        ObjectNode item = new Obj()
                .req("field", str("Exact field label"))
                .req("operator", strEnum("Comparison operator", OPERATORS))
                .opt("value", str("Value to compare against"))
                .opt("value2", str("Upper bound for between/not_between"))
                .build();
        ObjectNode arr = NF.objectNode();
        arr.put("type", "array");
        arr.put("description", "One or more conditions for this rule");
        arr.put("minItems", 1);
        arr.set("items", item);
        return arr;
    }

    // ── tools ─────────────────────────────────────────────────────────────────

    /** All form-editing tools (13), in the order they are bound to the model. */
    public static final List<ToolSpec> ALL_FORM_TOOLS = List.of(
            tool("add_field",
                    "Add a new field to a form section. Use this whenever the user asks to add a field, question, or input.",
                    new Obj()
                            .req("label", str("The display label for the field, e.g. \"Full Name\""))
                            .req("fieldType", strEnum("The type of input field", FieldTypes.ALL))
                            .opt("required", bool("Whether the field is required"))
                            .opt("sectionIndex", integer("Zero-based index of the target section", 0))
                            .opt("options", strArray("Options list for select/radio/checkbox fields"))
                            .opt("isSupplement", bool("Whether the field is a supplemental/supplementary question. Set to true if the user requests it to be under a supplement/supplementary section or part, or asks to mark it as a supplement question."))),
            tool("add_section",
                    "Add a new section (group of fields) to the form.",
                    new Obj().req("title", str("Title of the new section"))),
            tool("remove_field",
                    "Remove an existing field from a section. Use the exact field label as fieldId.",
                    new Obj()
                            .req("fieldId", str("Exact label of the field to remove, e.g. \"Full Name\""))
                            .opt("sectionIndex", integer("Section index where the field lives — omit to search all sections", 0))),
            tool("remove_section",
                    "Remove an entire section and all its fields from the form. Cannot remove the last remaining section.",
                    new Obj().req("sectionIndex", integer("Zero-based index of the section to remove", 0))),
            tool("update_field_options",
                    "Set or replace the options list for a select, radio, or checkbox field. Use the exact field label as fieldId.",
                    new Obj()
                            .req("fieldId", str("Exact label of the field to update, e.g. \"Country\""))
                            .req("options", strArray("New options list"))),
            tool("update_field",
                    "Update properties of an existing field (label, type, required, options, or a pre-filled value). Use the exact field label as fieldId.",
                    new Obj()
                            .req("fieldId", str("Exact current label of the field to update"))
                            .opt("sectionIndex", integer("Section index where the field lives", 0))
                            .opt("label", str("New label for the field"))
                            .opt("fieldType", strEnum("New field type", FieldTypes.ALL))
                            .opt("required", bool("New required flag"))
                            .opt("options", strArray("New options list"))
                            .opt("value", str("Pre-filled default value (used when filling from a document)"))
                            .opt("isSupplement", bool("Whether the field is a supplemental/supplementary question. Set to true if the user asks to categorize or mark it as a supplement/supplementary question/field, or false to move it to standard fields."))),
            tool("update_section_title",
                    "Rename an existing section.",
                    new Obj()
                            .req("sectionIndex", integer("Zero-based index of the section to rename", 0))
                            .req("title", str("New section title"))),
            tool("update_title",
                    "Update the overall form title.",
                    new Obj().req("title", str("New form title"))),
            tool("update_description",
                    "Update the overall form description.",
                    new Obj().req("description", str("New form description"))),
            tool("set_field_validation",
                    "Set or update field-level validation constraints on an existing field (min/max length, numeric range, date range, regex pattern). Use the exact field label as fieldId.",
                    new Obj()
                            .req("fieldId", str("Exact label of the field to update, e.g. \"Email\""))
                            .opt("sectionIndex", integer("Section index where the field lives", 0))
                            .opt("minLength", integer("Minimum character length (text fields)", 0))
                            .opt("maxLength", integer("Maximum character length (text fields)", 0))
                            .opt("min", number("Minimum numeric value (number fields)"))
                            .opt("max", number("Maximum numeric value (number fields)"))
                            .opt("minDate", str("Earliest allowed date as YYYY-MM-DD, or \"today\""))
                            .opt("maxDate", str("Latest allowed date as YYYY-MM-DD, or \"today\""))
                            .opt("minTime", str("Earliest allowed time as HH:MM"))
                            .opt("maxTime", str("Latest allowed time as HH:MM"))
                            .opt("minDateTime", str("Earliest allowed date-time as YYYY-MM-DDTHH:MM"))
                            .opt("maxDateTime", str("Latest allowed date-time as YYYY-MM-DDTHH:MM"))
                            .opt("minMonth", str("Earliest allowed month as YYYY-MM"))
                            .opt("maxMonth", str("Latest allowed month as YYYY-MM"))
                            .opt("minYear", number("Earliest allowed year (4 digits)"))
                            .opt("maxYear", number("Latest allowed year (4 digits)"))
                            .opt("startRequired", bool("Whether the start date in a range is required"))
                            .opt("endRequired", bool("Whether the end date in a range is required"))
                            .opt("regex", str("Regex pattern the value must match"))
                            .opt("message", str("Custom error message shown when validation fails"))),
            tool("add_process_rule",
                    "Add a process-level (submission-gating) validation rule. These run at final submission. Use \"error\" severity to hard-block, \"warning\" to allow override with a manager code.",
                    new Obj()
                            .req("field", str("Exact field label the rule evaluates"))
                            .req("operator", strEnum("Comparison operator", OPERATORS))
                            .opt("value", str("Value to compare against (leave empty for is_empty/is_not_empty)"))
                            .opt("value2", str("Upper bound for between/not_between operators"))
                            .req("message", str("Error message shown to the user when this rule fails"))
                            .opt("severity", strEnum("\"error\" hard-blocks submission; \"warning\" can be overridden with a manager code",
                                    List.of("error", "warning")))),
            tool("add_page_rule",
                    "Add a page-level (cross-field) validation rule to a section. These are enforced before the user can advance to the next section.",
                    new Obj()
                            .opt("sectionIndex", integer("Zero-based index of the section to add the rule to", 0))
                            .req("conditions", condition())
                            .opt("logic", strEnum("Whether ALL (AND) or ANY (OR) conditions must pass", List.of("AND", "OR")))
                            .req("message", str("Error message shown when the rule fails"))),
            tool("add_override_code",
                    "Add a manager override code that satisfies a specific warning-severity process rule.",
                    new Obj()
                            .req("ruleId", str("The id of the warning-severity process rule this code overrides"))
                            .req("code", str("The override code string, e.g. \"MGR-2024\""))));

    /** Knowledge base search tool used when filling forms. */
    public static final ToolSpec KB_SEARCH_TOOL = tool(KB_SEARCH_TOOL_NAME,
            "Search the user's knowledge base for information to help fill form fields. Use this when you need specific information about the user (name, email, address, company details, etc.) that might be stored in their knowledge base. Call this tool with relevant search queries for each field you need to fill.",
            new Obj()
                    .req("query", str("The search query - be specific about what information you need (e.g., \"user full name\", \"email address\", \"company name\", \"phone number\")"))
                    .opt("limit", integer("Maximum number of results to return", 1)));

    private static final Map<String, ToolSpec> TOOL_MAP = new LinkedHashMap<>();

    static {
        for (ToolSpec t : ALL_FORM_TOOLS) {
            TOOL_MAP.put(t.name(), t);
        }
    }

    /**
     * Converts the tool calls returned by the model into the action payloads the client applies:
     * <code>{ type: name, ...args }</code>. Unknown tool names are skipped. Calls whose arguments
     * lack a required property fail like a schema validation error would.
     */
    public static List<ObjectNode> executeToolCalls(List<ToolCall> toolCalls) {
        List<ObjectNode> actions = new ArrayList<>();
        if (toolCalls == null) {
            return actions;
        }
        for (ToolCall call : toolCalls) {
            ToolSpec spec = TOOL_MAP.get(call.name());
            if (spec == null) {
                continue;
            }
            JsonNode args = call.args();
            validateRequired(spec, args);
            ObjectNode action = NF.objectNode();
            action.put("type", call.name());
            if (args != null && args.isObject()) {
                action.setAll((ObjectNode) args.deepCopy());
            }
            actions.add(action);
        }
        return actions;
    }

    private static void validateRequired(ToolSpec spec, JsonNode args) {
        JsonNode required = spec.parameters().get("required");
        if (required == null) {
            return;
        }
        List<String> missing = new ArrayList<>();
        for (Iterator<JsonNode> it = required.elements(); it.hasNext(); ) {
            String name = it.next().asText();
            if (args == null || !args.hasNonNull(name)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Received tool input did not match expected schema for "
                    + spec.name() + ": missing " + String.join(", ", missing));
        }
    }

    /**
     * Runs the <code>search_knowledge_base</code> tool: semantic search restricted to the user,
     * formatted as text for the model. Never throws; errors are returned as text like the source.
     */
    public static String searchKnowledgeBase(VectorStore vectorStore, JsonNode args, Long userId) {
        try {
            if (userId == null) {
                return "Error: User ID not provided for knowledge base search.";
            }
            String query = args != null && args.hasNonNull("query") ? args.get("query").asText() : "";
            int limit = 5;
            if (args != null && args.hasNonNull("limit") && args.get("limit").asInt(0) != 0) {
                limit = args.get("limit").asInt();
            }
            List<VectorStore.SearchHit> results = vectorStore.search(query, userId, limit);
            if (results.isEmpty()) {
                return "No relevant information found in knowledge base for query: \"" + query + "\"";
            }
            StringBuilder formatted = new StringBuilder();
            for (int i = 0; i < results.size(); i++) {
                if (i > 0) formatted.append("\n\n");
                formatted.append("Result ").append(i + 1).append(": ").append(results.get(i).content());
            }
            return "Found " + results.size() + " relevant item(s) in knowledge base:\n\n" + formatted;
        } catch (Exception e) {
            return "Error searching knowledge base: " + e.getMessage();
        }
    }

    /** Names of the form tools (for diagnostics and tests). */
    public static List<String> toolNames() {
        return ALL_FORM_TOOLS.stream().map(ToolSpec::name).collect(Collectors.toList());
    }
}
