package com.formbuilder.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validation and rule engine (server side). Operates on Jackson {@link JsonNode} structures and
 * mirrors the JavaScript semantics (truthiness, String()/Number() coercions) of the original service.
 */
@Service
public class RuleEngine {

    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> SELECTION_TYPES =
            Set.of("checkbox_group", "multiselect", "select", "radio", "checkbox");
    private static final Set<String> FILE_TYPES = Set.of(
            "file_upload", "multiple_file_upload", "image_upload", "drag_drop_upload", "doc_preview");
    private static final Set<String> TEXT_LIKE = Set.of("text", "textarea", "email", "password", "phone", "url");
    private static final Set<String> SINGLE_OPTION = Set.of("radio_group", "dropdown", "select", "radio");
    private static final Set<String> MULTI_OPTION = Set.of("checkbox_group", "multiselect", "checkbox");

    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern PHONE = Pattern.compile("\\+?[\\d\\s\\-()]{7,20}");
    private static final Pattern URL = Pattern.compile(
            "(https?://)?(www\\.)?[-a-zA-Z0-9@:%._+~#=]{1,256}\\.[a-zA-Z0-9()]{1,6}\\b([-a-zA-Z0-9()@:%_+.~#?&/=\\s]*)");
    private static final Pattern MONTH = Pattern.compile("\\d{4}-\\d{2}");
    private static final Pattern YEAR = Pattern.compile("\\d{4}");
    private static final Pattern NUMBER = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?");
    private static final Pattern DATE_ONLY = Pattern.compile("(\\d{4})(?:-(\\d{2})(?:-(\\d{2}))?)?");
    private static final Pattern DATE_TIME = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,9}))?)?(Z|[+-]\\d{2}:?\\d{2})?");

    // ─── JS-semantics helpers ────────────────────────────────────────────────

    /** Null-safe object property access; returns null when absent (JS undefined). */
    static JsonNode get(JsonNode obj, String name) {
        return obj != null && obj.isObject() ? obj.get(name) : null;
    }

    /** JavaScript truthiness. */
    static boolean isTruthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isBoolean()) return n.booleanValue();
        if (n.isNumber()) {
            double d = n.doubleValue();
            return d != 0 && !Double.isNaN(d);
        }
        if (n.isTextual()) return !n.textValue().isEmpty();
        return true;
    }

    private static boolean isNullish(JsonNode n) {
        return n == null || n.isNull() || n.isMissingNode();
    }

    /** JavaScript String(x). */
    static String jsString(JsonNode n) {
        if (n == null || n.isMissingNode()) return "undefined";
        if (n.isNull()) return "null";
        if (n.isTextual()) return n.textValue();
        if (n.isBoolean()) return String.valueOf(n.booleanValue());
        if (n.isNumber()) return n.isIntegralNumber() ? n.asText() : formatNumber(n.doubleValue());
        if (n.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) sb.append(',');
                JsonNode e = n.get(i);
                if (!isNullish(e)) sb.append(jsString(e));
            }
            return sb.toString();
        }
        return "[object Object]";
    }

    static String formatNumber(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
        if (d == Math.rint(d) && Math.abs(d) < 9e18) return Long.toString((long) d);
        return new BigDecimal(Double.toString(d)).stripTrailingZeros().toPlainString();
    }

    /** JavaScript Number(x). */
    static double numberOf(JsonNode n) {
        if (n == null || n.isMissingNode()) return Double.NaN;
        if (n.isNull()) return 0;
        if (n.isBoolean()) return n.booleanValue() ? 1 : 0;
        if (n.isNumber()) return n.doubleValue();
        if (n.isTextual()) return parseNumber(n.textValue());
        if (n.isArray()) return parseNumber(jsString(n));
        return Double.NaN;
    }

    static double parseNumber(String s) {
        String t = s.strip();
        if (t.isEmpty()) return 0;
        if (t.equals("Infinity") || t.equals("+Infinity")) return Double.POSITIVE_INFINITY;
        if (t.equals("-Infinity")) return Double.NEGATIVE_INFINITY;
        if (NUMBER.matcher(t).matches()) {
            try {
                return Double.parseDouble(t);
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    private static String strOrEmpty(JsonNode n) {
        return isNullish(n) ? "" : jsString(n);
    }

    private static String strIfTruthy(JsonNode n) {
        return isTruthy(n) ? jsString(n) : "";
    }

    private static boolean has(JsonNode v, String key) {
        return v.has(key);
    }

    private static double num(JsonNode v, String key) {
        return numberOf(v.get(key));
    }

    private static String str(JsonNode v, String key) {
        return jsString(v.get(key));
    }

    // ─── Operator evaluator ──────────────────────────────────────────────────

    public boolean evaluateRule(JsonNode rule, JsonNode data) {
        JsonNode fieldNode = get(rule, "field");
        JsonNode fieldValue = get(data, jsString(fieldNode));
        JsonNode value = get(rule, "value");
        JsonNode value2 = get(rule, "value2");
        String operator = jsString(get(rule, "operator"));

        switch (operator) {
            case "equals":
                return strOrEmpty(fieldValue).equals(strOrEmpty(value));
            case "not_equals":
                return !strOrEmpty(fieldValue).equals(strOrEmpty(value));
            case "contains":
                return strIfTruthy(fieldValue).toLowerCase(Locale.ROOT)
                        .contains(strIfTruthy(value).toLowerCase(Locale.ROOT));
            case "greater_than":
                return (isTruthy(fieldValue) ? numberOf(fieldValue) : 0) > numberOf(value);
            case "less_than":
                return (isTruthy(fieldValue) ? numberOf(fieldValue) : 0) < numberOf(value);
            case "between": {
                double n = numberOf(fieldValue);
                return n >= numberOf(value) && n <= numberOf(value2);
            }
            case "not_between": {
                double n = numberOf(fieldValue);
                return n < numberOf(value) || n > numberOf(value2);
            }
            case "regex":
                try {
                    String pattern = value == null ? "" : jsString(value);
                    return Pattern.compile(pattern).matcher(strIfTruthy(fieldValue)).find();
                } catch (PatternSyntaxException e) {
                    return false;
                }
            case "is_empty":
                return !isTruthy(fieldValue) || jsString(fieldValue).strip().isEmpty();
            case "is_not_empty":
                return isTruthy(fieldValue) && !jsString(fieldValue).strip().isEmpty();
            default:
                return true;
        }
    }

    public boolean evaluateRuleGroup(JsonNode rules, String logic, JsonNode data) {
        if (rules == null || !rules.isArray() || rules.isEmpty()) return true;
        if ("OR".equals(logic)) {
            for (JsonNode r : rules) if (evaluateRule(r, data)) return true;
            return false;
        }
        for (JsonNode r : rules) if (!evaluateRule(r, data)) return false;
        return true;
    }

    public boolean isFieldVisible(JsonNode field, JsonNode formData) {
        JsonNode rules = get(field, "visibilityRules");
        if (rules == null || !rules.isArray() || rules.isEmpty()) return true;
        JsonNode logicNode = get(field, "visibilityLogic");
        String logic = isTruthy(logicNode) ? jsString(logicNode) : "AND";
        return evaluateRuleGroup(rules, logic, formData);
    }

    // ─── Dates ───────────────────────────────────────────────────────────────

    private static JsonNode resolveDate(JsonNode val) {
        if (!isTruthy(val)) return null;
        if (val.isTextual() && "today".equals(val.textValue())) {
            return new TextNode(LocalDate.now(ZoneOffset.UTC).toString());
        }
        return val;
    }

    /** JS new Date(x).getTime() equivalent; null for an invalid date. Strings without an offset are read as UTC. */
    static Double parseDate(JsonNode n) {
        if (n == null || n.isMissingNode()) return null;
        if (n.isNull()) return 0.0;
        if (n.isNumber() || n.isBoolean()) {
            double d = numberOf(n);
            return Double.isNaN(d) ? null : d;
        }
        if (n.isTextual()) return parseDateString(n.textValue());
        return null;
    }

    static Double parseDateString(String raw) {
        String s = raw.strip();
        try {
            Matcher m = DATE_ONLY.matcher(s);
            if (m.matches()) {
                int y = Integer.parseInt(m.group(1));
                int mo = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
                int d = m.group(3) == null ? 1 : Integer.parseInt(m.group(3));
                return (double) LocalDate.of(y, mo, d).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            }
            m = DATE_TIME.matcher(s);
            if (m.matches()) {
                int sec = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
                int nanos = 0;
                if (m.group(7) != null) {
                    String frac = (m.group(7) + "000000000").substring(0, 9);
                    nanos = Integer.parseInt(frac);
                }
                LocalDateTime ldt = LocalDateTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                        Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)),
                        sec, nanos);
                ZoneOffset off = ZoneOffset.UTC;
                String z = m.group(8);
                if (z != null && !z.equals("Z")) {
                    String digits = z.substring(1).replace(":", "");
                    int total = Integer.parseInt(digits.substring(0, 2)) * 3600 + Integer.parseInt(digits.substring(2)) * 60;
                    off = ZoneOffset.ofTotalSeconds(z.charAt(0) == '-' ? -total : total);
                }
                return (double) ldt.toInstant(off).toEpochMilli();
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    private static boolean before(Double a, Double b) {
        return a != null && b != null && a < b;
    }

    // ─── Parsing helpers ─────────────────────────────────────────────────────

    private static List<String> getOptionsArray(JsonNode options) {
        List<String> out = new ArrayList<>();
        if (!isTruthy(options)) return out;
        if (options.isArray()) {
            for (JsonNode o : options) out.add(jsString(o).strip());
        } else if (options.isTextual()) {
            for (String o : options.textValue().split("\n", -1)) {
                String t = o.strip();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    /** typeof value === 'object' ? value : JSON.parse(value || '{}'). Throws IllegalArgumentException when unparsable. */
    private static JsonNode parseJsonish(JsonNode value) {
        if (value == null) return NF.objectNode();
        if (value.isNull() || value.isContainerNode()) return value;
        if (!isTruthy(value)) return NF.objectNode();
        try {
            JsonNode p = MAPPER.readTree(jsString(value));
            if (p == null || p.isMissingNode()) throw new IllegalArgumentException("empty json");
            return p;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static ObjectNode obj(String k1, JsonNode v1, String k2, String v2) {
        ObjectNode o = NF.objectNode();
        o.set(k1, isTruthy(v1) ? v1 : new TextNode(""));
        o.put(k2, v2);
        return o;
    }

    private static List<JsonNode> toFiles(JsonNode value, boolean main) {
        List<JsonNode> out = new ArrayList<>();
        if (!isTruthy(value)) return out;
        if (value.isContainerNode()) {
            if (value.isArray()) {
                value.forEach(out::add);
            } else if (isTruthy(get(value, "name")) || isTruthy(get(value, "size"))) {
                out.add(value);
            } else if (main) {
                JsonNode files = get(value, "files");
                if (files != null && files.isArray()) files.forEach(out::add);
                else out.add(value);
            }
        } else if (value.isTextual() && !value.textValue().strip().isEmpty()) {
            String s = value.textValue();
            if (s.startsWith("[") || s.startsWith("{")) {
                try {
                    JsonNode parsed = MAPPER.readTree(s);
                    if (parsed == null || parsed.isMissingNode()) throw new IllegalArgumentException();
                    if (parsed.isArray()) parsed.forEach(out::add);
                    else out.add(parsed);
                } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
                    out.add(nameNode(s));
                }
            } else {
                out.add(nameNode(s));
            }
        }
        return out;
    }

    private static ObjectNode nameNode(String name) {
        ObjectNode o = NF.objectNode();
        o.put("name", name);
        return o;
    }

    // ─── Field-level validation ──────────────────────────────────────────────

    /**
     * Validates a single field value. Returns an error message, or null when valid (or when the
     * field is hidden by its visibility rules).
     */
    public String validateField(JsonNode field, JsonNode value, JsonNode formData) {
        if (field == null || !field.isObject()) return null;
        JsonNode vNode = field.get("validation");
        JsonNode v = vNode != null && vNode.isObject() ? vNode : NF.objectNode();
        JsonNode typeNode = field.get("type");
        String type = typeNode != null && typeNode.isTextual() ? typeNode.textValue() : "";

        // 0. Conditional visibility — hidden fields bypass validation completely
        if (!isFieldVisible(field, formData)) return null;

        // 1. Required check depending on type
        // A numeric 0 is a real value for number fields (it must still be range-checked).
        boolean isValueEmpty = (!isTruthy(value) && !(value != null && value.isNumber()))
                || jsString(value).strip().isEmpty();
        JsonNode parsedEmailConfirm = null;
        JsonNode parsedPasswordConfirm = null;
        List<JsonNode> parsedFiles = new ArrayList<>();
        List<JsonNode> selections = new ArrayList<>();

        if (SELECTION_TYPES.contains(type)) {
            if (value != null && value.isArray()) {
                value.forEach(selections::add);
            } else if (value != null && value.isTextual() && !value.textValue().strip().isEmpty()) {
                String s = value.textValue();
                boolean done = false;
                if (s.startsWith("[")) {
                    try {
                        JsonNode p = MAPPER.readTree(s);
                        if (p != null && p.isArray()) {
                            p.forEach(selections::add);
                            done = true;
                        }
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                        // fall through to comma split
                    }
                }
                if (!done) {
                    for (String part : s.split(",", -1)) selections.add(new TextNode(part.strip()));
                }
            }
            isValueEmpty = selections.isEmpty();
        } else if ("email_confirm".equals(type)) {
            try {
                parsedEmailConfirm = parseJsonish(value);
            } catch (IllegalArgumentException e) {
                parsedEmailConfirm = obj("email", value, "confirmEmail", "");
            }
            JsonNode email = get(parsedEmailConfirm, "email");
            isValueEmpty = !isTruthy(email) || jsString(email).strip().isEmpty();
        } else if ("password_confirm".equals(type)) {
            try {
                parsedPasswordConfirm = parseJsonish(value);
            } catch (IllegalArgumentException e) {
                parsedPasswordConfirm = obj("password", value, "confirmPassword", "");
            }
            JsonNode pw = get(parsedPasswordConfirm, "password");
            isValueEmpty = !isTruthy(pw) || jsString(pw).strip().isEmpty();
        } else if ("checkbox_single".equals(type)) {
            isValueEmpty = !isChecked(value);
        } else if ("radio_yes_no".equals(type)) {
            isValueEmpty = !(value != null && value.isTextual()
                    && ("Yes".equals(value.textValue()) || "No".equals(value.textValue())));
        } else if ("dropdown".equals(type)) {
            JsonNode ph = v.get("placeholder");
            String placeholder = isTruthy(ph) ? jsString(ph) : "Select...";
            isValueEmpty = !isTruthy(value) || jsString(value).strip().isEmpty()
                    || (value.isTextual() && value.textValue().strip().equals(placeholder));
        } else if ("date_range".equals(type)) {
            JsonNode range = parseRange(value);
            JsonNode startVal = get(range, "startDate");
            JsonNode endVal = get(range, "endDate");
            boolean startRequired = isTruthy(field.get("required")) || isTruthy(v.get("startRequired"));
            boolean endRequired = isTruthy(field.get("required")) || isTruthy(v.get("endRequired"));
            if (startRequired && endRequired) {
                isValueEmpty = !isTruthy(startVal) || !isTruthy(endVal);
            } else if (startRequired) {
                isValueEmpty = !isTruthy(startVal);
            } else if (endRequired) {
                isValueEmpty = !isTruthy(endVal);
            } else {
                isValueEmpty = !isTruthy(startVal) && !isTruthy(endVal);
            }
        } else if (FILE_TYPES.contains(type)) {
            parsedFiles = toFiles(value, true);
            if ("doc_preview".equals(type)) {
                JsonNode targetFieldId = v.get("targetFileField");
                if (isTruthy(targetFieldId)) {
                    JsonNode targetVal = get(formData, jsString(targetFieldId));
                    if (isTruthy(targetVal)) {
                        List<JsonNode> targetFiles = toFiles(targetVal, false);
                        if (!targetFiles.isEmpty()) parsedFiles = targetFiles;
                    }
                }
            }
            isValueEmpty = parsedFiles.isEmpty();
        }

        if (isTruthy(field.get("required")) && isValueEmpty) {
            JsonNode label = field.get("label");
            return (isTruthy(label) ? jsString(label) : "This field") + " is required";
        }

        // 2. Mandatory single checkbox
        if ("checkbox_single".equals(type) && isTruthy(v.get("mandatoryChecked"))) {
            if (!isChecked(value)) {
                JsonNode msg = v.get("message");
                return isTruthy(msg) ? jsString(msg) : "You must check/agree to this field to proceed";
            }
        }

        if (isValueEmpty) return null;

        // 3. Type-specific validations
        boolean objectValue = value != null && (value.isContainerNode() || value.isNull());
        String strVal = objectValue ? "" : jsString(value).strip();

        if (TEXT_LIKE.contains(type)) {
            int len = strVal.length();
            if (has(v, "minLength") && len < num(v, "minLength")) {
                return "Minimum " + str(v, "minLength") + " characters required";
            }
            if (has(v, "maxLength") && len > num(v, "maxLength")) {
                return "Maximum " + str(v, "maxLength") + " characters allowed";
            }
        }

        if ("whole_number".equals(type)) {
            double n = numberOf(value);
            if (Double.isNaN(n)) return "Must be a valid number";
            if (n % 1 != 0) return "Must be a whole number (no decimals)";
            if (has(v, "min") && n < num(v, "min")) return "Minimum value is " + str(v, "min");
            if (has(v, "max") && n > num(v, "max")) return "Maximum value is " + str(v, "max");
        }

        if ("decimal_number".equals(type)) {
            double n = numberOf(value);
            if (Double.isNaN(n)) return "Must be a valid number";
            if (has(v, "min") && n < num(v, "min")) return "Minimum value is " + str(v, "min");
            if (has(v, "max") && n > num(v, "max")) return "Maximum value is " + str(v, "max");
            if (has(v, "decimalPlaces")) {
                String[] parts = strVal.split("\\.", -1);
                if (parts.length > 1 && parts[1].length() > num(v, "decimalPlaces")) {
                    return "Maximum " + str(v, "decimalPlaces") + " decimal places allowed";
                }
            }
        }

        if ("currency".equals(type)) {
            double n = numberOf(value);
            if (Double.isNaN(n)) return "Must be a valid currency amount";
            if (has(v, "min") && n < num(v, "min")) {
                return "Minimum amount is $" + String.format(Locale.ROOT, "%.2f", num(v, "min"));
            }
            if (has(v, "max") && n > num(v, "max")) {
                return "Maximum amount is $" + String.format(Locale.ROOT, "%.2f", num(v, "max"));
            }
            double decPlaces = has(v, "decimalPlaces") ? num(v, "decimalPlaces") : 2;
            String[] parts = strVal.split("\\.", -1);
            if (parts.length > 1 && parts[1].length() > decPlaces) {
                return "Maximum " + formatNumber(decPlaces) + " decimal places allowed";
            }
        }

        if ("percentage".equals(type)) {
            double n = numberOf(value);
            if (Double.isNaN(n)) return "Must be a valid percentage";
            if (has(v, "min") && n < num(v, "min")) return "Minimum percentage is " + str(v, "min") + "%";
            if (has(v, "max") && n > num(v, "max")) return "Maximum percentage is " + str(v, "max") + "%";
        }

        if ("email".equals(type)) {
            if (!EMAIL.matcher(strVal).matches()) return "Enter a valid email address";
        }

        if ("email_confirm".equals(type)) {
            String email = jsString(get(parsedEmailConfirm, "email")).strip();
            String confirmEmail = jsString(get(parsedEmailConfirm, "confirmEmail")).strip();
            if (!EMAIL.matcher(email).matches()) return "Enter a valid primary email address";
            if (has(v, "maxLength") && email.length() > num(v, "maxLength")) {
                return "Primary email exceeds maximum " + str(v, "maxLength") + " characters";
            }
            if (confirmEmail.isEmpty()) return "Confirm email is required";
            if (!email.equals(confirmEmail)) return "Confirm email does not match primary email";
        }

        if ("password_confirm".equals(type)) {
            JsonNode password = get(parsedPasswordConfirm, "password");
            JsonNode confirmPassword = get(parsedPasswordConfirm, "confirmPassword");
            if (password != null && password.isTextual()) {
                int len = password.textValue().length();
                if (has(v, "minLength") && len < num(v, "minLength")) {
                    return "Password must be at least " + str(v, "minLength") + " characters";
                }
                if (has(v, "maxLength") && len > num(v, "maxLength")) {
                    return "Password maximum length is " + str(v, "maxLength") + " characters";
                }
            }
            if (!isTruthy(confirmPassword)) return "Confirm password is required";
            if (password == null || !password.equals(confirmPassword)) {
                return "Confirm password does not match primary password";
            }
        }

        if ("phone".equals(type)) {
            if (!PHONE.matcher(strVal).matches()) {
                return "Enter a valid phone number (digits, spaces, hyphens, and parentheses only)";
            }
        }

        if ("url".equals(type)) {
            if (!URL.matcher(strVal).matches()) return "Enter a valid web address";
        }

        if ("date".equals(type)) {
            Double input = parseDate(value);
            if (input == null) return "Invalid date";
            JsonNode minDate = resolveDate(v.get("minDate"));
            JsonNode maxDate = resolveDate(v.get("maxDate"));
            if (minDate != null && before(input, parseDate(minDate))) {
                return "Date must be on or after " + jsString(minDate);
            }
            if (maxDate != null && before(parseDate(maxDate), input)) {
                return "Date must be on or before " + jsString(maxDate);
            }
        }

        if ("date_range".equals(type)) {
            JsonNode range = parseRange(value);
            JsonNode startVal = get(range, "startDate");
            JsonNode endVal = get(range, "endDate");
            boolean startRequired = isTruthy(field.get("required")) || isTruthy(v.get("startRequired"));
            boolean endRequired = isTruthy(field.get("required")) || isTruthy(v.get("endRequired"));
            if (startRequired && (!isTruthy(startVal) || jsString(startVal).strip().isEmpty())) {
                return "Start date is required";
            }
            if (endRequired && (!isTruthy(endVal) || jsString(endVal).strip().isEmpty())) {
                return "End date is required";
            }
            if (isTruthy(startVal) && !isTruthy(endVal) && endRequired) {
                return "End date is required when start date is entered";
            }
            if (isTruthy(endVal) && !isTruthy(startVal) && startRequired) {
                return "Start date is required when end date is entered";
            }
            if (isTruthy(startVal) && isTruthy(endVal)) {
                Double s = parseDate(startVal);
                Double e = parseDate(endVal);
                if (s == null) return "Invalid start date";
                if (e == null) return "Invalid end date";
                if (e < s) return "End date should be greater than or equal to start date";
            }
        }

        if ("time".equals(type)) {
            String sv = jsString(value);
            if (isTruthy(v.get("minTime")) && sv.compareTo(str(v, "minTime")) < 0) {
                return "Time must be at or after " + str(v, "minTime");
            }
            if (isTruthy(v.get("maxTime")) && sv.compareTo(str(v, "maxTime")) > 0) {
                return "Time must be at or before " + str(v, "maxTime");
            }
        }

        if ("datetime".equals(type)) {
            Double input = parseDate(value);
            if (input == null) return "Invalid date-time format";
            if (isTruthy(v.get("minDateTime"))) {
                Double min = parseDate(v.get("minDateTime"));
                if (min != null && input < min) {
                    return "Date-time must be on or after " + str(v, "minDateTime").replaceFirst("T", " ");
                }
            }
            if (isTruthy(v.get("maxDateTime"))) {
                Double max = parseDate(v.get("maxDateTime"));
                if (max != null && input > max) {
                    return "Date-time must be on or before " + str(v, "maxDateTime").replaceFirst("T", " ");
                }
            }
        }

        if ("month".equals(type)) {
            if (!MONTH.matcher(strVal).matches()) return "Enter a valid month in YYYY-MM format";
            if (isTruthy(v.get("minMonth")) && strVal.compareTo(str(v, "minMonth")) < 0) {
                return "Month must be on or after " + str(v, "minMonth");
            }
            if (isTruthy(v.get("maxMonth")) && strVal.compareTo(str(v, "maxMonth")) > 0) {
                return "Month must be on or before " + str(v, "maxMonth");
            }
        }

        if ("year".equals(type)) {
            String ys = jsString(value).strip();
            if (!YEAR.matcher(ys).matches()) return "Year must be exactly 4 digits (e.g., 2024)";
            double yr = parseNumber(ys);
            if (has(v, "minYear") && yr < num(v, "minYear")) return "Year must be on or after " + str(v, "minYear");
            if (has(v, "maxYear") && yr > num(v, "maxYear")) return "Year must be on or before " + str(v, "maxYear");
        }

        if (SINGLE_OPTION.contains(type)) {
            List<String> opts = getOptionsArray(field.get("options"));
            if (!opts.isEmpty() && !opts.contains(strVal)) {
                return "Selected option is invalid or not in configured list";
            }
        }

        if (MULTI_OPTION.contains(type)) {
            if (has(v, "minSelections") && selections.size() < num(v, "minSelections")) {
                JsonNode msg = v.get("message");
                if (isTruthy(msg)) return jsString(msg);
                return "Select at least " + str(v, "minSelections") + " option" + (isOne(v.get("minSelections")) ? "" : "s");
            }
            if (has(v, "maxSelections") && selections.size() > num(v, "maxSelections")) {
                JsonNode msg = v.get("message");
                if (isTruthy(msg)) return jsString(msg);
                return "Select no more than " + str(v, "maxSelections") + " option" + (isOne(v.get("maxSelections")) ? "" : "s");
            }
            List<String> opts = getOptionsArray(field.get("options"));
            if (!opts.isEmpty()) {
                for (JsonNode sel : selections) {
                    boolean known = sel.isTextual() && opts.contains(sel.textValue());
                    if (!known && isTruthy(sel)) {
                        return "Selected option \"" + jsString(sel) + "\" is invalid";
                    }
                }
            }
        }

        if (FILE_TYPES.contains(type)) {
            String fileError = validateFiles(type, v, parsedFiles);
            if (fileError != null) return fileError;
        }

        if (isTruthy(v.get("regex"))) {
            try {
                if (!Pattern.compile(str(v, "regex")).matcher(strVal).find()) {
                    JsonNode msg = v.get("message");
                    return isTruthy(msg) ? jsString(msg) : "Invalid format";
                }
            } catch (PatternSyntaxException e) {
                return "Invalid regex pattern configured";
            }
        }

        return null;
    }

    private static boolean isOne(JsonNode n) {
        return n != null && n.isNumber() && n.doubleValue() == 1;
    }

    private static boolean isChecked(JsonNode value) {
        if (value == null) return false;
        if (value.isBoolean()) return value.booleanValue();
        return value.isTextual() && ("true".equals(value.textValue()) || "on".equals(value.textValue()));
    }

    private static JsonNode parseRange(JsonNode value) {
        try {
            return parseJsonish(value);
        } catch (IllegalArgumentException e) {
            return NF.objectNode();
        }
    }

    private String validateFiles(String type, JsonNode v, List<JsonNode> parsedFiles) {
        JsonNode allowedNode = v.get("allowedTypes");
        String allowed = isTruthy(allowedNode) ? jsString(allowedNode) : null;
        JsonNode maxSize = v.get("maxFileSize");

        switch (type) {
            case "file_upload": {
                String err = validateFileConstraints(parsedFiles.isEmpty() ? null : parsedFiles.get(0), allowed, maxSize);
                if (err != null) return err;
                break;
            }
            case "multiple_file_upload": {
                if (has(v, "minFiles") && parsedFiles.size() < num(v, "minFiles")) {
                    return "Please upload at least " + str(v, "minFiles") + " file(s)";
                }
                if (has(v, "maxFiles") && parsedFiles.size() > num(v, "maxFiles")) {
                    return "You can upload a maximum of " + str(v, "maxFiles") + " file(s)";
                }
                for (JsonNode f : parsedFiles) {
                    String err = validateFileConstraints(f, allowed, maxSize);
                    if (err != null) return err;
                }
                break;
            }
            case "image_upload": {
                String imgTypes = allowed != null ? allowed : ".png,.jpg,.jpeg,.gif,.webp";
                for (JsonNode f : parsedFiles) {
                    String err = validateFileConstraints(f, imgTypes, maxSize);
                    if (err != null) return err;
                }
                break;
            }
            case "drag_drop_upload": {
                if (has(v, "maxFiles") && parsedFiles.size() > num(v, "maxFiles")) {
                    return "You can upload a maximum of " + str(v, "maxFiles") + " file(s)";
                }
                for (JsonNode f : parsedFiles) {
                    String err = validateFileConstraints(f, allowed, maxSize);
                    if (err != null) return err;
                }
                break;
            }
            case "doc_preview": {
                JsonNode supportedNode = v.get("supportedPreviewTypes");
                String supported = isTruthy(supportedNode) ? jsString(supportedNode) : ".pdf,.png,.jpg,.jpeg,.gif,.txt";
                JsonNode file = parsedFiles.isEmpty() ? null : parsedFiles.get(0);
                if (isTruthy(file)) {
                    String name = strIfTruthy(get(file, "name"));
                    String mime = strIfTruthy(get(file, "type"));
                    String ext = extension(name);
                    boolean ok = false;
                    for (String raw : supported.split(",", -1)) {
                        String pattern = raw.strip().toLowerCase(Locale.ROOT);
                        if (pattern.equals("*") || pattern.equals("*/*")) ok = true;
                        else if (pattern.startsWith(".")) ok = ext.equals(pattern);
                        else ok = mime.equals(pattern) || ext.equals("." + pattern);
                        if (ok) break;
                    }
                    if (!ok) {
                        JsonNode msg = v.get("previewUnavailableMessage");
                        if (isTruthy(msg)) return jsString(msg);
                        return "Preview unavailable for file \"" + name + "\". Supported preview types: " + supported;
                    }
                } else {
                    return "Please upload a document to preview";
                }
                break;
            }
            default:
                break;
        }
        return null;
    }

    private static String extension(String name) {
        return "." + name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private String validateFileConstraints(JsonNode file, String allowedTypes, JsonNode maxSizeMB) {
        if (!isTruthy(file)) return null;
        String name = strIfTruthy(get(file, "name"));
        JsonNode sizeNode = get(file, "size");
        double size = isTruthy(sizeNode) ? numberOf(sizeNode) : 0;
        String mimeType = strIfTruthy(get(file, "type"));

        if (isTruthy(maxSizeMB) && size > numberOf(maxSizeMB) * 1024 * 1024) {
            return "File \"" + name + "\" exceeds the maximum allowed size of " + jsString(maxSizeMB) + " MB";
        }

        if (allowedTypes != null && !allowedTypes.strip().isEmpty()) {
            String ext = extension(name);
            boolean isAllowed = false;
            for (String raw : allowedTypes.split(",", -1)) {
                String pattern = raw.strip().toLowerCase(Locale.ROOT);
                if (pattern.equals("*") || pattern.equals("*/*")) {
                    isAllowed = true;
                } else if (pattern.startsWith(".")) {
                    isAllowed = ext.equals(pattern);
                } else if (pattern.endsWith("/*")) {
                    String mainType = pattern.split("/", -1)[0];
                    isAllowed = mimeType.startsWith(mainType + "/");
                } else {
                    isAllowed = mimeType.equals(pattern) || ext.equals("." + pattern);
                }
                if (isAllowed) break;
            }
            if (!isAllowed) {
                return "File \"" + name + "\" is of an unsupported type. Allowed types: " + allowedTypes;
            }
        }
        return null;
    }

    // ─── Process-level (submission gatekeeper) ───────────────────────────────

    private static boolean strictEquals(JsonNode a, JsonNode b) {
        if (a == null || b == null) return a == b;
        return a.equals(b);
    }

    /**
     * Evaluates the form's process rules against the submission. Returns a list of
     * {ruleId, message, severity} objects for every unmet rule that is not satisfied by a valid
     * manager override (overrides only apply to 'warning' severity; 'error' is a hard block).
     */
    public List<ObjectNode> evaluateProcessRules(JsonNode form, JsonNode submissionData, JsonNode overrides) {
        List<ObjectNode> results = new ArrayList<>();
        JsonNode rules = get(form, "validationRules");
        if (rules == null || !rules.isArray()) return results;
        JsonNode codes = get(form, "overrideCodes");

        for (JsonNode rule : rules) {
            if (evaluateRule(rule, submissionData)) continue;
            JsonNode id = get(rule, "id");
            JsonNode severity = get(rule, "severity");

            boolean hasOverride = false;
            if (severity != null && severity.isTextual() && "warning".equals(severity.textValue())
                    && overrides != null && overrides.isArray() && codes != null && codes.isArray()) {
                for (JsonNode o : overrides) {
                    if (!strictEquals(get(o, "ruleId"), id)) continue;
                    for (JsonNode c : codes) {
                        if (strictEquals(get(c, "code"), get(o, "code")) && strictEquals(get(c, "ruleId"), id)) {
                            hasOverride = true;
                            break;
                        }
                    }
                    if (hasOverride) break;
                }
            }

            if (!hasOverride) {
                ObjectNode r = NF.objectNode();
                r.set("ruleId", id == null ? NF.nullNode() : id);
                JsonNode msg = get(rule, "message");
                r.put("message", isTruthy(msg) ? jsString(msg) : "Validation rule failed");
                r.put("severity", isTruthy(severity) ? jsString(severity) : "error");
                results.add(r);
            }
        }
        return results;
    }

    // ─── Server-side validation using structure.sections ─────────────────────

    /**
     * Validates every field of the form. Prefers {@code form.structure.sections}; falls back to the
     * relational {@code form.Sections[].Fields[]} representation. Returns fieldId -> error message.
     */
    public Map<String, String> validateAllFields(JsonNode form, JsonNode data) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();

        JsonNode sections = get(get(form, "structure"), "sections");
        if (sections == null || !sections.isArray() || sections.isEmpty()) {
            sections = get(form, "Sections");
        }
        if (sections == null || !sections.isArray()) return fieldErrors;

        for (JsonNode section : sections) {
            JsonNode fields = get(section, "fields");
            if (!isTruthy(fields)) fields = get(section, "Fields");
            if (fields == null || !fields.isArray()) continue;
            for (JsonNode field : fields) {
                JsonNode idNode = get(field, "id");
                String fieldId = isTruthy(idNode) ? jsString(idNode) : jsString(get(field, "label"));
                String error = validateField(field, get(data, fieldId), data);
                if (error != null) fieldErrors.put(fieldId, error);
            }
        }
        return fieldErrors;
    }

    /** Convenience overload: builds a mutable array node of overrides (helper for callers). */
    public static ArrayNode newArray() {
        return NF.arrayNode();
    }
}
