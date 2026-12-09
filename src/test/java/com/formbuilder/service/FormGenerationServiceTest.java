package com.formbuilder.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.service.FormGenerationService.AssistantResponse;
import com.formbuilder.service.FormGenerationService.DocImage;
import com.formbuilder.service.FormGenerationService.GenerateParams;
import com.formbuilder.service.FormGenerationService.NormalizedForm;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FormGenerationServiceTest {

    private final FormGenerationService svc = new FormGenerationService();
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(String s) {
        try {
            return mapper.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private FormGenerationService.ModelInvoker fakeModel(String jsonPayload) {
        return content -> jsonPayload;
    }

    private GenerateParams params(FormGenerationService.ModelInvoker model, String mode, String input,
                                  List<DocImage> images, JsonNode existing) {
        return new GenerateParams(model, mode, input, images, null, null, existing, null, null);
    }

    private long count(List<ObjectNode> actions, String type) {
        return actions.stream().filter(a -> type.equals(a.get("type").asText())).count();
    }

    // --- parseModelJson ---

    @Test
    void parsesCleanJson() {
        assertEquals(json("{\"a\":1}"), svc.parseModelJson("{\"a\": 1}"));
    }

    @Test
    void stripsJsonFences() {
        assertEquals(json("{\"a\":1}"), svc.parseModelJson("```json\n{\"a\": 1}\n```"));
    }

    @Test
    void stripsBareFences() {
        assertEquals(json("{\"a\":1}"), svc.parseModelJson("```\n{\"a\": 1}\n```"));
    }

    @Test
    void extractsJsonEmbeddedInProse() {
        assertEquals(json("{\"a\":1}"),
                svc.parseModelJson("Sure! Here you go:\n{\"a\": 1}\nHope that helps."));
    }

    @Test
    void throwsClearErrorWhenNoJsonObject() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> svc.parseModelJson("no json here at all"));
        assertTrue(ex.getMessage().contains("did not return a parsable JSON object"));
    }

    // --- validateClassification ---

    @Test
    void honorsDeclaredChatIntent() {
        assertEquals("chat", svc.validateClassification(json("{\"intent\":\"chat\",\"reply\":\"Hi there!\"}")));
    }

    @Test
    void honorsDeclaredBuildFormIntent() {
        assertEquals("build_form", svc.validateClassification(json("{\"intent\":\"build_form\",\"sections\":[]}")));
    }

    @Test
    void honorsDeclaredEditFormIntent() {
        assertEquals("edit_form", svc.validateClassification(json("{\"intent\":\"edit_form\"}")));
    }

    @Test
    void overridesChatToBuildFormWhenSectionsProduced() {
        assertEquals("build_form", svc.validateClassification(
                json("{\"intent\":\"chat\",\"sections\":[{\"title\":\"X\",\"fields\":[{\"label\":\"Y\"}]}]}")));
    }

    @Test
    void fallsBackToChatWhenIntentMissingAndNoSections() {
        assertEquals("chat", svc.validateClassification(json("{\"reply\":\"hello\"}")));
    }

    @Test
    void fallsBackToBuildFormWhenIntentMissingButSectionsPresent() {
        assertEquals("build_form", svc.validateClassification(
                json("{\"sections\":[{\"title\":\"X\",\"fields\":[{\"label\":\"Y\"}]}]}")));
    }

    @Test
    void fallsBackSafelyOnGarbageIntent() {
        assertEquals("chat", svc.validateClassification(json("{\"intent\":\"do_something_weird\",\"reply\":\"hi\"}")));
    }

    // --- normalizeGeneratedForm ---

    @Test
    void dropsSectionsWithZeroValidFields() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"title\":\"T\",\"description\":\"D\",\"sections\":["
                + "{\"title\":\"Empty Section\",\"fields\":[]},"
                + "{\"title\":\"Real Section\",\"fields\":[{\"label\":\"Name\",\"type\":\"text\"}]}]}"));
        assertEquals(1, r.sections().size());
        assertEquals("Real Section", r.sections().get(0).title());
    }

    @Test
    void mergesDuplicateSectionTitlesCaseInsensitivelyAndDedupesFields() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"title\":\"T\",\"description\":\"D\",\"sections\":["
                + "{\"title\":\"Personal Information\",\"fields\":[{\"label\":\"Full Name\",\"type\":\"text\"}]},"
                + "{\"title\":\"personal information\",\"fields\":[{\"label\":\"Full Name\",\"type\":\"text\"},"
                + "{\"label\":\"DOB\",\"type\":\"date\"}]}]}"));
        assertEquals(1, r.sections().size());
        assertEquals(2, r.sections().get(0).fields().size());
        assertEquals(List.of("Full Name", "DOB"),
                r.sections().get(0).fields().stream().map(FormGenerationService.NormalizedField::label).toList());
    }

    @Test
    void keepsLegitimateSingleFieldSection() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"title\":\"T\",\"description\":\"D\",\"sections\":["
                + "{\"title\":\"Signature\",\"fields\":[{\"label\":\"Signature\",\"type\":\"signature\"}]}]}"));
        assertEquals(1, r.sections().size());
        assertEquals(1, r.sections().get(0).fields().size());
    }

    @Test
    void fallsBackToTextForUnknownFieldType() {
        NormalizedForm r = svc.normalizeGeneratedForm(json(
                "{\"sections\":[{\"title\":\"S\",\"fields\":[{\"label\":\"Weird\",\"type\":\"not_a_real_type\"}]}]}"));
        assertEquals("text", r.sections().get(0).fields().get(0).type());
    }

    @Test
    void acceptsEveryOfficialFieldTypeUnchanged() {
        assertEquals(36, FieldTypes.ALL.size());
        List<String> fields = new ArrayList<>();
        for (int i = 0; i < FieldTypes.ALL.size(); i++) {
            fields.add("{\"label\":\"Field " + i + "\",\"type\":\"" + FieldTypes.ALL.get(i) + "\"}");
        }
        NormalizedForm r = svc.normalizeGeneratedForm(json(
                "{\"sections\":[{\"title\":\"S\",\"fields\":[" + String.join(",", fields) + "]}]}"));
        for (int i = 0; i < FieldTypes.ALL.size(); i++) {
            assertEquals(FieldTypes.ALL.get(i), r.sections().get(0).fields().get(i).type());
        }
    }

    @Test
    void ignoresFieldsWithBlankLabels() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"sections\":[{\"title\":\"S\",\"fields\":["
                + "{\"label\":\"   \",\"type\":\"text\"},{\"label\":\"Valid\",\"type\":\"text\"}]}]}"));
        assertEquals(1, r.sections().get(0).fields().size());
        assertEquals("Valid", r.sections().get(0).fields().get(0).label());
    }

    @Test
    void producesZeroSectionsWhenNothingUsable() {
        assertEquals(0, svc.normalizeGeneratedForm(json("{}")).sections().size());
    }

    @Test
    void preservesSectionOrder() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"sections\":["
                + "{\"title\":\"Section A\",\"fields\":[{\"label\":\"F1\",\"type\":\"text\"}]},"
                + "{\"title\":\"Section B\",\"fields\":[{\"label\":\"F2\",\"type\":\"text\"}]},"
                + "{\"title\":\"Section C\",\"fields\":[{\"label\":\"F3\",\"type\":\"text\"}]}]}"));
        assertEquals(List.of("Section A", "Section B", "Section C"),
                r.sections().stream().map(FormGenerationService.NormalizedSection::title).toList());
    }

    @Test
    void defaultsBlankSectionTitleAndNormalizesFlags() {
        NormalizedForm r = svc.normalizeGeneratedForm(json("{\"sections\":[{\"title\":\"  \",\"fields\":["
                + "{\"label\":\" A \",\"type\":\" email \",\"required\":1,\"isSupplement\":true,\"options\":[\"x\",\"\",5]}]}]}"));
        assertEquals("General Information", r.sections().get(0).title());
        FormGenerationService.NormalizedField f = r.sections().get(0).fields().get(0);
        assertEquals("A", f.label());
        assertEquals("email", f.type());
        assertTrue(f.required());
        assertTrue(f.isSupplement());
        assertEquals(List.of("x"), f.options());
    }

    // --- structureToActions ---

    private NormalizedForm form(String title, String desc, String sectionsJson) {
        return svc.normalizeGeneratedForm(json("{\"title\":\"" + title + "\",\"description\":\"" + desc
                + "\",\"sections\":" + sectionsJson + "}"));
    }

    @Test
    void emitsTitleAndDescriptionBeforeSectionActions() {
        List<ObjectNode> actions = svc.structureToActions(
                form("My Form", "Desc", "[{\"title\":\"S\",\"fields\":[{\"label\":\"F\"}]}]"), null);
        assertEquals("update_title", actions.get(0).get("type").asText());
        assertEquals("update_description", actions.get(1).get("type").asText());
    }

    @Test
    void reusesExistingEmptyPlaceholderSections() {
        JsonNode existing = json("[{\"title\":\"Untitled Section\",\"fields\":[]}]");
        List<ObjectNode> actions = svc.structureToActions(
                form("T", "D", "[{\"title\":\"Personal Info\",\"fields\":[{\"label\":\"Name\",\"type\":\"text\"}]}]"),
                existing);
        assertEquals(1, count(actions, "update_section_title") + count(actions, "add_section"));
        assertEquals(1, count(actions, "update_section_title"));
    }

    @Test
    void addsNewSectionsWhenExistingHaveFields() {
        JsonNode existing = json("[{\"title\":\"Existing\",\"fields\":[{\"label\":\"X\"}]}]");
        List<ObjectNode> actions = svc.structureToActions(
                form("T", "D", "[{\"title\":\"New Section\",\"fields\":[{\"label\":\"Name\",\"type\":\"text\"}]}]"),
                existing);
        ObjectNode firstSection = actions.stream()
                .filter(a -> a.get("type").asText().equals("add_section") || a.get("type").asText().equals("update_section_title"))
                .findFirst().orElseThrow();
        assertEquals("add_section", firstSection.get("type").asText());
    }

    @Test
    void addFieldActionsCarryCorrectSectionIndex() {
        List<ObjectNode> actions = svc.structureToActions(form("T", "D", "["
                + "{\"title\":\"S0\",\"fields\":[{\"label\":\"A\",\"type\":\"text\"}]},"
                + "{\"title\":\"S1\",\"fields\":[{\"label\":\"B\",\"type\":\"text\"},{\"label\":\"C\",\"type\":\"text\"}]}]"), null);
        List<ObjectNode> fa = actions.stream().filter(a -> a.get("type").asText().equals("add_field")).toList();
        assertEquals(0, fa.get(0).get("sectionIndex").asInt());
        assertEquals(1, fa.get(1).get("sectionIndex").asInt());
        assertEquals(1, fa.get(2).get("sectionIndex").asInt());
        assertEquals("text", fa.get(0).get("fieldType").asText());
    }

    // --- summarizeFormStructure ---

    @Test
    void summarizeReturnsPlaceholderForEmpty() {
        assertEquals("No sections yet.", svc.summarizeFormStructure(null));
        assertEquals("No sections yet.", svc.summarizeFormStructure(json("[]")));
    }

    @Test
    void summarizeSerializesSectionsAndOptions() {
        String summary = svc.summarizeFormStructure(json(
                "[{\"title\":\"S\",\"fields\":[{\"label\":\"F\",\"type\":\"dropdown\",\"required\":true,\"options\":[\"A\",\"B\"]}]}]"));
        JsonNode parsed = json(summary);
        assertEquals(0, parsed.get(0).get("sectionIndex").asInt());
        assertEquals(json("[\"A\",\"B\"]"), parsed.get(0).get("fields").get(0).get("options"));
        assertTrue(!parsed.get(0).get("fields").get(0).has("validation"));
    }

    // --- generateAssistantResponse: chat ---

    @Test
    void hiClassifiedAsChatProducesNoActions() {
        AssistantResponse r = svc.generateAssistantResponse(params(
                fakeModel("{\"intent\":\"chat\",\"reply\":\"Hi! How can I help you build your form today?\"}"),
                "text", "Hi", null, json("[]")));
        assertEquals("chat", r.intent());
        assertEquals(0, r.actions().size());
        assertTrue(r.reply().length() > 0);
    }

    @Test
    void thanksClassifiedAsChatProducesNoActions() {
        AssistantResponse r = svc.generateAssistantResponse(params(
                fakeModel("{\"intent\":\"chat\",\"reply\":\"You're welcome!\"}"), "text", "thanks!", null, json("[]")));
        assertEquals("chat", r.intent());
        assertTrue(r.actions().isEmpty());
    }

    // --- build_form ---

    @Test
    void vagueBuildFormIsNormalizedIntoActions() {
        AssistantResponse r = svc.generateAssistantResponse(params(fakeModel("{\"intent\":\"build_form\","
                + "\"reply\":\"I've built your job application form.\",\"title\":\"Job Application\","
                + "\"description\":\"Apply for a position\",\"sections\":["
                + "{\"title\":\"Personal Information\",\"fields\":[{\"label\":\"Full Name\",\"type\":\"text\",\"required\":true},"
                + "{\"label\":\"Email\",\"type\":\"email\",\"required\":true}]},"
                + "{\"title\":\"Employment History\",\"fields\":[{\"label\":\"Previous Employer\",\"type\":\"text\",\"required\":false}]}]}"),
                "text", "make a job application form", null, json("[]")));
        assertEquals("build_form", r.intent());
        assertEquals("Job Application", r.title());
        assertEquals(2, count(r.actions(), "add_section"));
        assertEquals(3, count(r.actions(), "add_field"));
    }

    @Test
    void buildFormWithDuplicateAndEmptySectionIsCleanedUp() {
        AssistantResponse r = svc.generateAssistantResponse(params(fakeModel("{\"intent\":\"build_form\","
                + "\"title\":\"Contact Us\",\"sections\":["
                + "{\"title\":\"Contact Details\",\"fields\":[{\"label\":\"Email\",\"type\":\"email\"}]},"
                + "{\"title\":\"contact details\",\"fields\":[{\"label\":\"Phone\",\"type\":\"phone\"}]},"
                + "{\"title\":\"Empty One\",\"fields\":[]}]}"), "text", "contact form", null, json("[]")));
        assertEquals(1, count(r.actions(), "add_section"));
        assertEquals(2, count(r.actions(), "add_field"));
        assertEquals("I've built out \"Contact Us\".", r.reply());
    }

    // --- edit_form ---

    @Test
    void editFormReturnsNoActions() {
        AssistantResponse r = svc.generateAssistantResponse(params(
                fakeModel("{\"intent\":\"edit_form\",\"reply\":\"Sure, adding that field now.\"}"), "text",
                "add a phone number field to the contact section", null,
                json("[{\"title\":\"Contact\",\"fields\":[{\"label\":\"Email\"}]}]")));
        assertEquals("edit_form", r.intent());
        assertTrue(r.actions().isEmpty());
    }

    // --- document mode ---

    private static final String TWO_SCREENS = "{\"intent\":\"build_form\",\"title\":\"Multi-Screen Form\",\"sections\":["
            + "{\"title\":\"Screen 1: Login\",\"fields\":[{\"label\":\"Username\",\"type\":\"text\"},{\"label\":\"Password\",\"type\":\"password\"}]},"
            + "{\"title\":\"Screen 2: Profile\",\"fields\":[{\"label\":\"Bio\",\"type\":\"textarea\"}]}]}";

    @Test
    void documentModePreservesOneSectionPerImageAndOrder() {
        List<DocImage> images = List.of(new DocImage("image/png", "AAA", "screen1.png"),
                new DocImage("image/png", "BBB", "screen2.png"));
        AssistantResponse r = svc.generateAssistantResponse(
                params(fakeModel(TWO_SCREENS), "document", "build this", images, json("[]")));
        assertEquals("build_form", r.intent());
        assertEquals(List.of("Screen 1: Login", "Screen 2: Profile"),
                r.actions().stream().filter(a -> a.get("type").asText().equals("add_section"))
                        .map(a -> a.get("title").asText()).toList());
    }

    @Test
    void documentModePassesEachImageAsDistinctContentPart() {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        FormGenerationService.ModelInvoker model = content -> {
            captured.set(content);
            return "{\"intent\":\"build_form\",\"sections\":[{\"title\":\"S\",\"fields\":[{\"label\":\"F\",\"type\":\"text\"}]}]}";
        };
        List<DocImage> images = List.of(new DocImage("image/png", "AAA", "a.png"),
                new DocImage("image/jpeg", "BBB", "b.jpg"));
        svc.generateAssistantResponse(params(model, "document", "build this", images, json("[]")));
        List<JsonNode> imageParts = new ArrayList<>();
        captured.get().forEach(p -> {
            if ("image_url".equals(p.get("type").asText())) imageParts.add(p);
        });
        assertEquals(2, imageParts.size());
        assertTrue(imageParts.get(0).get("image_url").get("url").asText().startsWith("data:image/png;base64,"));
        assertTrue(imageParts.get(1).get("image_url").get("url").asText().startsWith("data:image/jpeg;base64,"));
    }

    // --- resilience ---

    @Test
    void malformedModelJsonSurfacesClearError() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> svc.generateAssistantResponse(params(
                        fakeModel("I cannot comply with that request."), "text", "anything", null, json("[]"))));
        assertTrue(ex.getMessage().contains("did not return a parsable JSON object"));
    }

    @Test
    void fencedBuildFormResponseStillParses() {
        AssistantResponse r = svc.generateAssistantResponse(params(fakeModel(
                "```json\n{\"intent\":\"build_form\",\"title\":\"T\",\"sections\":[{\"title\":\"S\",\"fields\":[{\"label\":\"F\",\"type\":\"text\"}]}]}\n```"),
                "text", "x", null, json("[]")));
        assertEquals("build_form", r.intent());
        assertEquals("T", r.title());
    }

    @Test
    void rejectsMissingModel() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> svc.generateAssistantResponse(params(null, "text", "x", null, null)));
        assertTrue(ex.getMessage().contains("requires a model with an invoke() method"));
    }

    @Test
    void promptContainsAllowedTypesAndImageRule() {
        String prompt = svc.buildAssistantPrompt(new FormGenerationService.PromptParams("document", 2, "hello doc",
                null, null, null, null));
        assertTrue(prompt.contains(String.join("|", FieldTypes.ALL)));
        assertTrue(prompt.contains("Multiple images (2)"));
        assertTrue(prompt.contains("hello doc"));
    }
}
