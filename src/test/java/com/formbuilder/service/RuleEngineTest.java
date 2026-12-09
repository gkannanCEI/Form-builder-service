package com.formbuilder.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleEngineTest {

    private final RuleEngine engine = new RuleEngine();
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode j(String s) {
        try {
            return mapper.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String validate(String field, String value) {
        return engine.validateField(j(field), value == null ? null : j(value), j("{}"));
    }

    private boolean rule(String rule, String data) {
        return engine.evaluateRule(j(rule), j(data));
    }

    // --- operators ---

    @Test
    void equalsAndNotEquals() {
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"equals\",\"value\":\"5\"}", "{\"a\":5}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"equals\",\"value\":\"x\"}", "{\"a\":\"y\"}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"equals\",\"value\":\"\"}", "{}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"not_equals\",\"value\":\"x\"}", "{\"a\":\"y\"}"));
    }

    @Test
    void contains() {
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"contains\",\"value\":\"ELL\"}", "{\"a\":\"hello\"}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"contains\",\"value\":\"zz\"}", "{\"a\":\"hello\"}"));
    }

    @Test
    void numericComparisons() {
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"greater_than\",\"value\":\"3\"}", "{\"a\":\"10\"}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"less_than\",\"value\":3}", "{\"a\":10}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"between\",\"value\":1,\"value2\":10}", "{\"a\":5}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"between\",\"value\":1,\"value2\":10}", "{\"a\":11}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"not_between\",\"value\":1,\"value2\":10}", "{\"a\":11}"));
    }

    @Test
    void regexAndEmptiness() {
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"regex\",\"value\":\"^ab+$\"}", "{\"a\":\"abbb\"}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"regex\",\"value\":\"(\"}", "{\"a\":\"abbb\"}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"is_empty\"}", "{\"a\":\"  \"}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"is_not_empty\"}", "{\"a\":\"x\"}"));
        assertFalse(rule("{\"field\":\"a\",\"operator\":\"is_not_empty\"}", "{}"));
        assertTrue(rule("{\"field\":\"a\",\"operator\":\"unknown_op\"}", "{}"));
    }

    @Test
    void ruleGroupAndOr() {
        JsonNode rules = j("[{\"field\":\"a\",\"operator\":\"equals\",\"value\":\"1\"},"
                + "{\"field\":\"b\",\"operator\":\"equals\",\"value\":\"2\"}]");
        JsonNode data = j("{\"a\":\"1\",\"b\":\"3\"}");
        assertFalse(engine.evaluateRuleGroup(rules, "AND", data));
        assertTrue(engine.evaluateRuleGroup(rules, "OR", data));
        assertTrue(engine.evaluateRuleGroup(j("[]"), "AND", data));
    }

    // --- visibility ---

    @Test
    void conditionalVisibility() {
        JsonNode field = j("{\"id\":\"f\",\"type\":\"text\",\"required\":true,\"label\":\"F\","
                + "\"visibilityRules\":[{\"field\":\"show\",\"operator\":\"equals\",\"value\":\"yes\"}]}");
        assertFalse(engine.isFieldVisible(field, j("{\"show\":\"no\"}")));
        assertTrue(engine.isFieldVisible(field, j("{\"show\":\"yes\"}")));
        assertNull(engine.validateField(field, null, j("{\"show\":\"no\"}")));
        assertEquals("F is required", engine.validateField(field, null, j("{\"show\":\"yes\"}")));
    }

    // --- required / text ---

    @Test
    void requiredUsesLabelOrDefault() {
        assertEquals("Name is required", validate("{\"type\":\"text\",\"label\":\"Name\",\"required\":true}", "\"  \""));
        assertEquals("This field is required", validate("{\"type\":\"text\",\"required\":true}", null));
        assertNull(validate("{\"type\":\"text\"}", null));
    }

    @Test
    void textLengthLimits() {
        String f = "{\"type\":\"text\",\"validation\":{\"minLength\":3,\"maxLength\":5}}";
        assertEquals("Minimum 3 characters required", validate(f, "\"ab\""));
        assertEquals("Maximum 5 characters allowed", validate(f, "\"abcdef\""));
        assertNull(validate(f, "\"abcd\""));
    }

    @Test
    void customRegex() {
        String f = "{\"type\":\"text\",\"validation\":{\"regex\":\"^[A-Z]+$\",\"message\":\"Caps only\"}}";
        assertEquals("Caps only", validate(f, "\"abc\""));
        assertNull(validate(f, "\"ABC\""));
        assertEquals("Invalid regex pattern configured",
                validate("{\"type\":\"text\",\"validation\":{\"regex\":\"(\"}}", "\"abc\""));
    }

    // --- format ---

    @Test
    void emailFormat() {
        String f = "{\"type\":\"email\"}";
        assertEquals("Enter a valid email address", validate(f, "\"not-an-email\""));
        assertNull(validate(f, "\"a@b.co\""));
    }

    @Test
    void phoneAndUrlFormat() {
        assertNull(validate("{\"type\":\"phone\"}", "\"+1 (555) 123-4567\""));
        assertTrue(validate("{\"type\":\"phone\"}", "\"abc\"").startsWith("Enter a valid phone number"));
        assertNull(validate("{\"type\":\"url\"}", "\"https://example.com/path\""));
        assertEquals("Enter a valid web address", validate("{\"type\":\"url\"}", "\"nope\""));
    }

    @Test
    void emailConfirm() {
        String f = "{\"type\":\"email_confirm\",\"required\":true,\"label\":\"E\"}";
        assertEquals("E is required", validate(f, "{\"email\":\"\"}"));
        assertEquals("Enter a valid primary email address", validate(f, "{\"email\":\"x\",\"confirmEmail\":\"x\"}"));
        assertEquals("Confirm email is required", validate(f, "{\"email\":\"a@b.co\",\"confirmEmail\":\"\"}"));
        assertEquals("Confirm email does not match primary email",
                validate(f, "{\"email\":\"a@b.co\",\"confirmEmail\":\"c@b.co\"}"));
        assertNull(validate(f, "{\"email\":\"a@b.co\",\"confirmEmail\":\"a@b.co\"}"));
        // JSON string input
        assertNull(validate(f, "\"{\\\"email\\\":\\\"a@b.co\\\",\\\"confirmEmail\\\":\\\"a@b.co\\\"}\""));
    }

    @Test
    void passwordConfirm() {
        String f = "{\"type\":\"password_confirm\",\"validation\":{\"minLength\":6}}";
        assertEquals("Password must be at least 6 characters", validate(f, "{\"password\":\"abc\",\"confirmPassword\":\"abc\"}"));
        assertEquals("Confirm password is required", validate(f, "{\"password\":\"abcdef\"}"));
        assertEquals("Confirm password does not match primary password",
                validate(f, "{\"password\":\"abcdef\",\"confirmPassword\":\"abcdeg\"}"));
        assertNull(validate(f, "{\"password\":\"abcdef\",\"confirmPassword\":\"abcdef\"}"));
    }

    // --- numeric range ---

    @Test
    void wholeNumber() {
        String f = "{\"type\":\"whole_number\",\"validation\":{\"min\":1,\"max\":10}}";
        assertEquals("Must be a valid number", validate(f, "\"abc\""));
        assertEquals("Must be a whole number (no decimals)", validate(f, "\"2.5\""));
        assertEquals("Minimum value is 1", validate(f, "0"));
        assertEquals("Maximum value is 10", validate(f, "11"));
        assertNull(validate(f, "5"));
    }

    @Test
    void decimalNumber() {
        String f = "{\"type\":\"decimal_number\",\"validation\":{\"min\":0,\"max\":10,\"decimalPlaces\":2}}";
        assertEquals("Maximum 2 decimal places allowed", validate(f, "\"1.234\""));
        assertEquals("Maximum value is 10", validate(f, "10.5"));
        assertNull(validate(f, "\"1.23\""));
    }

    @Test
    void currency() {
        String f = "{\"type\":\"currency\",\"validation\":{\"min\":1,\"max\":100}}";
        assertEquals("Minimum amount is $1.00", validate(f, "0.5"));
        assertEquals("Maximum amount is $100.00", validate(f, "101"));
        assertEquals("Maximum 2 decimal places allowed", validate(f, "\"5.123\""));
        assertEquals("Must be a valid currency amount", validate(f, "\"x\""));
        assertNull(validate(f, "\"5.12\""));
    }

    @Test
    void percentage() {
        String f = "{\"type\":\"percentage\",\"validation\":{\"min\":0,\"max\":100}}";
        assertEquals("Maximum percentage is 100%", validate(f, "101"));
        assertEquals("Minimum percentage is 0%", validate(f, "-1"));
        assertNull(validate(f, "50"));
    }

    // --- dates ---

    @Test
    void datePicker() {
        String f = "{\"type\":\"date\",\"validation\":{\"minDate\":\"2024-01-01\",\"maxDate\":\"2024-12-31\"}}";
        assertEquals("Invalid date", validate(f, "\"garbage\""));
        assertEquals("Date must be on or after 2024-01-01", validate(f, "\"2023-12-31\""));
        assertEquals("Date must be on or before 2024-12-31", validate(f, "\"2025-01-01\""));
        assertNull(validate(f, "\"2024-06-15\""));
    }

    @Test
    void dateTodayShorthand() {
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        String f = "{\"type\":\"date\",\"validation\":{\"maxDate\":\"today\"}}";
        assertNull(validate(f, "\"2000-01-01\""));
        assertEquals("Date must be on or before " + today, validate(f, "\"2999-01-01\""));
    }

    @Test
    void dateRange() {
        String f = "{\"type\":\"date_range\",\"required\":true}";
        assertEquals("This field is required", validate(f, "{\"startDate\":\"2024-01-01\"}"));
        assertEquals("End date should be greater than or equal to start date",
                validate(f, "{\"startDate\":\"2024-02-01\",\"endDate\":\"2024-01-01\"}"));
        assertNull(validate(f, "{\"startDate\":\"2024-01-01\",\"endDate\":\"2024-02-01\"}"));
    }

    @Test
    void timeMonthYear() {
        assertEquals("Time must be at or after 09:00",
                validate("{\"type\":\"time\",\"validation\":{\"minTime\":\"09:00\"}}", "\"08:30\""));
        assertEquals("Time must be at or before 17:00",
                validate("{\"type\":\"time\",\"validation\":{\"maxTime\":\"17:00\"}}", "\"17:30\""));
        assertEquals("Enter a valid month in YYYY-MM format", validate("{\"type\":\"month\"}", "\"2024/05\""));
        assertEquals("Month must be on or after 2024-03",
                validate("{\"type\":\"month\",\"validation\":{\"minMonth\":\"2024-03\"}}", "\"2024-01\""));
        assertEquals("Year must be exactly 4 digits (e.g., 2024)", validate("{\"type\":\"year\"}", "\"24\""));
        assertEquals("Year must be on or before 2030",
                validate("{\"type\":\"year\",\"validation\":{\"maxYear\":2030}}", "\"2031\""));
        assertNull(validate("{\"type\":\"year\",\"validation\":{\"maxYear\":2030}}", "\"2020\""));
    }

    @Test
    void datetime() {
        String f = "{\"type\":\"datetime\",\"validation\":{\"minDateTime\":\"2024-01-01T10:00\"}}";
        assertEquals("Invalid date-time format", validate(f, "\"nope\""));
        assertEquals("Date-time must be on or after 2024-01-01 10:00", validate(f, "\"2024-01-01T09:00\""));
        assertNull(validate(f, "\"2024-01-01T11:00\""));
    }

    // --- choice types ---

    @Test
    void singleChoiceOptions() {
        String f = "{\"type\":\"radio_group\",\"options\":\"A\\nB\\nC\"}";
        assertEquals("Selected option is invalid or not in configured list", validate(f, "\"Z\""));
        assertNull(validate(f, "\"B\""));
    }

    @Test
    void dropdownPlaceholderIsEmpty() {
        String f = "{\"type\":\"dropdown\",\"required\":true,\"label\":\"D\",\"options\":[\"A\",\"B\"]}";
        assertEquals("D is required", validate(f, "\"Select...\""));
        assertNull(validate(f, "\"A\""));
    }

    @Test
    void multiSelection() {
        String f = "{\"type\":\"checkbox_group\",\"options\":[\"A\",\"B\",\"C\"],"
                + "\"validation\":{\"minSelections\":2,\"maxSelections\":2}}";
        assertEquals("Select at least 2 options", validate(f, "[\"A\"]"));
        assertEquals("Select no more than 2 options", validate(f, "[\"A\",\"B\",\"C\"]"));
        assertEquals("Selected option \"Z\" is invalid", validate(f, "[\"A\",\"Z\"]"));
        assertNull(validate(f, "\"A,B\""));
        assertEquals("x is required",
                validate("{\"type\":\"multiselect\",\"required\":true,\"label\":\"x\"}", "[]"));
    }

    @Test
    void yesNoAndCheckboxSingle() {
        assertEquals("Q is required", validate("{\"type\":\"radio_yes_no\",\"required\":true,\"label\":\"Q\"}", "\"Maybe\""));
        assertNull(validate("{\"type\":\"radio_yes_no\",\"required\":true}", "\"Yes\""));
        String f = "{\"type\":\"checkbox_single\",\"validation\":{\"mandatoryChecked\":true}}";
        assertEquals("You must check/agree to this field to proceed", validate(f, "false"));
        assertNull(validate(f, "true"));
        assertNull(validate(f, "\"on\""));
    }

    // --- files ---

    @Test
    void fileUpload() {
        String f = "{\"type\":\"file_upload\",\"required\":true,\"label\":\"Doc\","
                + "\"validation\":{\"allowedTypes\":\".pdf\",\"maxFileSize\":1}}";
        assertEquals("Doc is required", validate(f, null));
        assertEquals("File \"a.exe\" is of an unsupported type. Allowed types: .pdf",
                validate(f, "{\"name\":\"a.exe\",\"size\":10}"));
        assertEquals("File \"a.pdf\" exceeds the maximum allowed size of 1 MB",
                validate(f, "{\"name\":\"a.pdf\",\"size\":2000000}"));
        assertNull(validate(f, "{\"name\":\"a.pdf\",\"size\":100}"));
        assertNull(validate(f, "\"a.pdf\""));
    }

    @Test
    void multipleFileAndImageUpload() {
        String m = "{\"type\":\"multiple_file_upload\",\"validation\":{\"minFiles\":2,\"maxFiles\":3}}";
        assertEquals("Please upload at least 2 file(s)", validate(m, "[{\"name\":\"a.txt\"}]"));
        assertEquals("You can upload a maximum of 3 file(s)",
                validate(m, "[{\"name\":\"a\"},{\"name\":\"b\"},{\"name\":\"c\"},{\"name\":\"d\"}]"));
        assertNull(validate(m, "[{\"name\":\"a\"},{\"name\":\"b\"}]"));
        String img = "{\"type\":\"image_upload\"}";
        assertTrue(validate(img, "{\"name\":\"a.txt\"}").contains("unsupported type"));
        assertNull(validate(img, "{\"name\":\"a.png\"}"));
        assertEquals("Image is required".length() > 0, true);
    }

    @Test
    void docPreview() {
        String f = "{\"type\":\"doc_preview\",\"validation\":{\"targetFileField\":\"up\"}}";
        JsonNode data = j("{\"up\":{\"name\":\"x.docx\"}}");
        assertEquals("Preview unavailable for file \"x.docx\". Supported preview types: .pdf,.png,.jpg,.jpeg,.gif,.txt",
                engine.validateField(j(f), j("\"ignored\""), data));
        assertNull(engine.validateField(j(f), null, j("{\"up\":{\"name\":\"x.pdf\"}}")));
    }

    // --- process rules ---

    @Test
    void processRulesWithOverrides() {
        JsonNode form = j("{\"validationRules\":["
                + "{\"id\":\"r1\",\"field\":\"age\",\"operator\":\"greater_than\",\"value\":17,\"severity\":\"warning\",\"message\":\"Too young\"},"
                + "{\"id\":\"r2\",\"field\":\"name\",\"operator\":\"is_not_empty\"}],"
                + "\"overrideCodes\":[{\"code\":\"MGR1\",\"ruleId\":\"r1\"}]}");
        JsonNode data = j("{\"age\":10}");

        List<ObjectNode> none = engine.evaluateProcessRules(form, data, null);
        assertEquals(2, none.size());
        assertEquals("Too young", none.get(0).get("message").asText());
        assertEquals("warning", none.get(0).get("severity").asText());
        assertEquals("Validation rule failed", none.get(1).get("message").asText());
        assertEquals("error", none.get(1).get("severity").asText());

        List<ObjectNode> good = engine.evaluateProcessRules(form, data, j("[{\"ruleId\":\"r1\",\"code\":\"MGR1\"}]"));
        assertEquals(1, good.size());
        assertEquals("r2", good.get(0).get("ruleId").asText());

        List<ObjectNode> bad = engine.evaluateProcessRules(form, data, j("[{\"ruleId\":\"r1\",\"code\":\"WRONG\"}]"));
        assertEquals(2, bad.size());

        // errors can never be overridden
        JsonNode errForm = j("{\"validationRules\":[{\"id\":\"r2\",\"field\":\"name\",\"operator\":\"is_not_empty\"}],"
                + "\"overrideCodes\":[{\"code\":\"X\",\"ruleId\":\"r2\"}]}");
        assertEquals(1, engine.evaluateProcessRules(errForm, j("{}"), j("[{\"ruleId\":\"r2\",\"code\":\"X\"}]")).size());
        assertTrue(engine.evaluateProcessRules(j("{}"), j("{}"), null).isEmpty());
    }

    // --- validateAllFields ---

    @Test
    void validateAllFieldsUsesStructureSections() {
        JsonNode form = j("{\"structure\":{\"sections\":[{\"fields\":["
                + "{\"id\":\"n\",\"type\":\"text\",\"label\":\"Name\",\"required\":true},"
                + "{\"id\":\"e\",\"type\":\"email\",\"label\":\"Email\"},"
                + "{\"label\":\"Age\",\"type\":\"whole_number\",\"validation\":{\"min\":18}}]}]}}");
        Map<String, String> errors = engine.validateAllFields(form, j("{\"e\":\"bad\",\"Age\":5}"));
        assertEquals(3, errors.size());
        assertEquals("Name is required", errors.get("n"));
        assertEquals("Enter a valid email address", errors.get("e"));
        assertEquals("Minimum value is 18", errors.get("Age"));
    }

    @Test
    void validateAllFieldsFallsBackToRelationalSections() {
        JsonNode form = j("{\"Sections\":[{\"Fields\":[{\"id\":\"n\",\"type\":\"text\",\"label\":\"Name\",\"required\":true}]}]}");
        Map<String, String> errors = engine.validateAllFields(form, j("{}"));
        assertEquals("Name is required", errors.get("n"));
        assertTrue(engine.validateAllFields(j("{}"), j("{}")).isEmpty());
    }
}
