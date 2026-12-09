package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.GrantsTestSchema;
import com.formbuilder.ai.ChatModelClient;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.security.JwtService;
import com.formbuilder.vector.VectorStore;
import jakarta.persistence.EntityManagerFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(AiControllerTest.FakeAiConfig.class)
class AiControllerTest {

    /** Scriptable fake chat model: no Gemini credentials or network needed. */
    static class FakeChatModel implements ChatModelClient {
        final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        volatile Function<ChatRequest, ChatResult> handler = r -> ChatResult.ofText("");

        @Override
        public ChatResult chat(ChatRequest request) {
            requests.add(request);
            return handler.apply(request);
        }

        void reset() {
            requests.clear();
            handler = r -> ChatResult.ofText("");
        }
    }

    static class FakeVectorStore implements VectorStore {
        volatile List<SearchHit> hits = new ArrayList<>();

        @Override
        public void upsert(String kbId, String content, Map<String, Object> metadata) {
        }

        @Override
        public void remove(String kbId) {
        }

        @Override
        public List<SearchHit> search(String query, Long userId, int limit) {
            return hits;
        }
    }

    @TestConfiguration
    static class FakeAiConfig {
        @Bean
        @Primary
        FakeChatModel fakeChatModel() {
            return new FakeChatModel();
        }

        @Bean
        @Primary
        FakeVectorStore fakeVectorStore() {
            return new FakeVectorStore();
        }
    }

    private static final String CLASSIFY_MARK = "Classify the intent and respond now";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private FakeChatModel fake;
    @Autowired
    private FakeVectorStore vectors;
    @Autowired
    private FormRepository formRepository;
    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @BeforeEach
    void reset() {
        fake.reset();
        vectors.hits = new ArrayList<>();
        GrantsTestSchema.ensure(grantsEmf);
    }

    private String bearer(long userId) {
        return "Bearer " + jwtService.generateToken(userId, "user");
    }

    private JsonNode postJson(String path, long userId, Object body, int expectedStatus) throws Exception {
        String res = mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(userId)).content(mapper.writeValueAsString(body)))
                .andExpect(status().is(expectedStatus))
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(res);
    }

    private ChatModelClient.ChatResult text(String s) {
        return ChatModelClient.ChatResult.ofText(s);
    }

    private ChatModelClient.ToolCall call(String name, Map<String, Object> args) {
        return new ChatModelClient.ToolCall(name, mapper.valueToTree(args));
    }

    // ------------------------------------------------------------------ auth

    @Test
    void everyEndpointRequiresAuthentication() throws Exception {
        for (String path : List.of("start", "clarify", "outline", "generate", "fill", "chat", "suggest-field",
                "filler-chat")) {
            mockMvc.perform(post("/api/ai/" + path).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(multipart("/api/ai/chat-with-doc")).andExpect(status().isUnauthorized());
        mockMvc.perform(multipart("/api/ai/filler-chat-with-doc")).andExpect(status().isUnauthorized());
        assertThat(fake.requests).isEmpty();
    }

    // ------------------------------------------------------------------ chat intent routing

    @Test
    void chatIntentReturnsPlainReplyWithoutActions() throws Exception {
        fake.handler = r -> text("{\"intent\":\"chat\",\"reply\":\"Hello there!\"}");

        JsonNode res = postJson("/api/ai/chat", 9101L, Map.of("sessionId", "s-chat", "input", "Hi"), 200);

        assertThat(res.get("message").asText()).isEqualTo("Hello there!");
        assertThat(res.get("actions")).isEmpty();
        assertThat(res.get("source").asText()).isEqualTo("chat");
        assertThat(fake.requests).hasSize(1);
        assertThat(fake.requests.get(0).userText()).contains(CLASSIFY_MARK).contains("Hi");
        assertThat(fake.requests.get(0).tools()).isEmpty();
    }

    @Test
    void buildFormIntentProducesStructureActions() throws Exception {
        fake.handler = r -> text("{\"intent\":\"build_form\",\"reply\":\"Built it.\",\"title\":\"Job Application\","
                + "\"description\":\"Apply here\",\"sections\":[{\"title\":\"Personal\",\"fields\":["
                + "{\"label\":\"Full Name\",\"type\":\"text\",\"required\":true},"
                + "{\"label\":\"Email\",\"type\":\"bogus\"}]}]}");

        JsonNode res = postJson("/api/ai/chat", 9102L,
                Map.of("sessionId", "s-build", "input", "make a job application form"), 200);

        assertThat(res.get("message").asText()).isEqualTo("Built it.");
        assertThat(res.get("source").asText()).isEqualTo("ai");
        JsonNode actions = res.get("actions");
        assertThat(actions.get(0).get("type").asText()).isEqualTo("update_title");
        assertThat(actions.get(1).get("type").asText()).isEqualTo("update_description");
        assertThat(actions.get(2).get("type").asText()).isEqualTo("add_section");
        assertThat(actions.get(3).get("type").asText()).isEqualTo("add_field");
        assertThat(actions.get(3).get("label").asText()).isEqualTo("Full Name");
        assertThat(actions.get(3).get("required").asBoolean()).isTrue();
        // an invalid type falls back to text
        assertThat(actions.get(4).get("fieldType").asText()).isEqualTo("text");
        assertThat(fake.requests).hasSize(1);
    }

    @Test
    void buildFormSourceIsKbWhenKnowledgeBaseHasResults() throws Exception {
        vectors.hits = List.of(new VectorStore.SearchHit("1", "Company: ACME", "{}", 0.1f));
        fake.handler = r -> text("{\"intent\":\"build_form\",\"reply\":\"ok\",\"title\":\"T\",\"sections\":["
                + "{\"title\":\"S\",\"fields\":[{\"label\":\"A\",\"type\":\"text\"}]}]}");

        JsonNode res = postJson("/api/ai/chat", 9103L, Map.of("sessionId", "s-kb", "input", "build a form"), 200);

        assertThat(res.get("source").asText()).isEqualTo("kb");
        assertThat(fake.requests.get(0).userText()).contains("Company: ACME");
    }

    @Test
    void editFormIntentFallsThroughToToolCalling() throws Exception {
        fake.handler = r -> {
            if (r.userText().contains(CLASSIFY_MARK)) {
                return text("{\"intent\":\"edit_form\",\"reply\":\"Sure\"}");
            }
            return new ChatModelClient.ChatResult("", List.of(
                    call("add_field", Map.of("label", "Phone", "fieldType", "phone", "sectionIndex", 0)),
                    call("update_title", Map.of("title", "New Title"))));
        };

        JsonNode res = postJson("/api/ai/chat", 9104L, Map.of("sessionId", "s-edit", "input", "add a phone field",
                "formContext", Map.of("title", "My Form", "sections", List.of(Map.of("title", "Main", "fields",
                        List.of(Map.of("label", "Name", "type", "text", "required", true)))))), 200);

        assertThat(res.get("actions")).hasSize(2);
        assertThat(res.get("actions").get(0).get("type").asText()).isEqualTo("add_field");
        assertThat(res.get("actions").get(0).get("label").asText()).isEqualTo("Phone");
        assertThat(res.get("actions").get(1).get("title").asText()).isEqualTo("New Title");
        assertThat(res.get("message").asText()).isEqualTo("Done — applied 2 change(s) to your form.");
        assertThat(res.get("source").asText()).isEqualTo("ai");

        ChatModelClient.ChatRequest toolRequest = fake.requests.get(1);
        assertThat(toolRequest.tools()).hasSize(13);
        assertThat(toolRequest.systemPrompt()).contains("You are an AI Form Builder assistant")
                .contains("Form title: \"My Form\"").contains("\"label\": \"Name\"");
        assertThat(toolRequest.userText()).isEqualTo("add a phone field");
    }

    @Test
    void classificationFailureFallsBackToToolCallingWithModelText() throws Exception {
        fake.handler = r -> {
            if (r.userText().contains(CLASSIFY_MARK)) {
                return text("this is not json at all");
            }
            return new ChatModelClient.ChatResult("Added the section.",
                    List.of(call("add_section", Map.of("title", "Extra"))));
        };

        JsonNode res = postJson("/api/ai/chat", 9105L, Map.of("sessionId", "s-fallback", "input", "add section"), 200);

        assertThat(res.get("message").asText()).isEqualTo("Added the section.");
        assertThat(res.get("actions")).hasSize(1);
        assertThat(res.get("actions").get(0).get("type").asText()).isEqualTo("add_section");
    }

    @Test
    void toolFlowWithNoToolCallsAndNoTextUsesDefaultMessage() throws Exception {
        fake.handler = r -> r.userText().contains(CLASSIFY_MARK) ? text("{\"intent\":\"edit_form\"}") : text("");

        JsonNode res = postJson("/api/ai/chat", 9106L, Map.of("sessionId", "s-empty", "input", "hmm"), 200);

        assertThat(res.get("message").asText()).isEqualTo("How can I help with your form?");
        assertThat(res.get("actions")).isEmpty();
    }

    @Test
    void chatHistoryIsKeptPerSession() throws Exception {
        fake.handler = r -> text("{\"intent\":\"chat\",\"reply\":\"first reply\"}");
        postJson("/api/ai/chat", 9107L, Map.of("sessionId", "s-hist", "input", "one"), 200);
        postJson("/api/ai/chat", 9107L, Map.of("sessionId", "s-hist", "input", "two"), 200);

        assertThat(fake.requests.get(1).userText()).contains("User: one").contains("Assistant: first reply");
    }

    // ------------------------------------------------------------------ wizard

    @Test
    void wizardStartClarifyOutlineAndGenerate() throws Exception {
        fake.handler = r -> {
            String t = r.userText();
            if (t.contains("propose a high-level outline")) {
                return text("```json\n{\"title\":\"  Survey \",\"description\":\" d \",\"sections\":["
                        + "{\"title\":\"People\",\"purpose\":\"who\"},{\"title\":\"people\"},{\"title\":\"\"}]}\n```");
            }
            if (t.contains("generate the full form structure")) {
                return text("{\"title\":\"Survey " + UUID.randomUUID() + "\",\"description\":\"d\",\"sections\":["
                        + "{\"title\":\"People\",\"fields\":[{\"label\":\"Name\",\"type\":\"text\",\"required\":true}]}]}");
            }
            if (t.contains("Provide a helpful response")) {
                return text("Tell me more.");
            }
            return text("What kind of survey?");
        };
        long user = 9201L;

        JsonNode start = postJson("/api/ai/start", user, Map.of("input", "a survey"), 200);
        String sessionId = start.get("sessionId").asText();
        assertThat(start.get("message").asText()).isEqualTo("What kind of survey?");
        assertThat(start.get("phase").asText()).isEqualTo("clarification");
        assertThat(fake.requests.get(0).userText()).contains("You are an AI Form Assistant").contains("a survey");

        JsonNode clarify = postJson("/api/ai/clarify", user, Map.of("sessionId", sessionId, "input", "for staff"), 200);
        assertThat(clarify.get("message").asText()).isEqualTo("Tell me more.");
        assertThat(clarify.get("phase").asText()).isEqualTo("clarification");

        JsonNode outline = postJson("/api/ai/outline", user, Map.of("sessionId", sessionId), 200);
        assertThat(outline.get("phase").asText()).isEqualTo("outline");
        assertThat(outline.at("/outline/title").asText()).isEqualTo("Survey");
        assertThat(outline.at("/outline/description").asText()).isEqualTo("d");
        assertThat(outline.at("/outline/sections")).hasSize(1);
        assertThat(outline.at("/outline/sections/0/purpose").asText()).isEqualTo("who");

        JsonNode generated = postJson("/api/ai/generate", user, Map.of("sessionId", sessionId), 200);
        UUID formId = UUID.fromString(generated.get("formId").asText());
        assertThat(formRepository.findById(formId)).isPresent();
        assertThat(formRepository.findById(formId).get().getCreatorId()).isEqualTo(user);
        assertThat(generated.at("/structure/sections")).hasSize(1);

        // the session is consumed by generate
        postJson("/api/ai/clarify", user, Map.of("sessionId", sessionId, "input", "x"), 404);
    }

    @Test
    void unknownOrForeignSessionReturns404() throws Exception {
        fake.handler = r -> text("hello");
        JsonNode res = postJson("/api/ai/clarify", 9301L, Map.of("sessionId", "nope", "input", "x"), 404);
        assertThat(res.get("error").asText()).isEqualTo("Session not found");
        postJson("/api/ai/outline", 9301L, Map.of("sessionId", "nope"), 404);
        postJson("/api/ai/generate", 9301L, Map.of("sessionId", "nope"), 404);

        String sessionId = postJson("/api/ai/start", 9302L, Map.of("input", "x"), 200).get("sessionId").asText();
        postJson("/api/ai/clarify", 9303L, Map.of("sessionId", sessionId, "input", "x"), 404);
    }

    @Test
    void outlineWithUnparsableModelOutputReturns500() throws Exception {
        fake.handler = r -> text("I cannot do json");
        String sessionId = postJson("/api/ai/start", 9304L, Map.of("input", "x"), 200).get("sessionId").asText();
        JsonNode res = postJson("/api/ai/outline", 9304L, Map.of("sessionId", sessionId), 500);
        assertThat(res.get("error").asText()).isEqualTo("AI failed to generate a valid outline.");
    }

    @Test
    void startIncludesKnowledgeBaseContext() throws Exception {
        vectors.hits = List.of(new VectorStore.SearchHit("1", "Org: Acme", "{}", 0.1f));
        fake.handler = r -> text("questions");
        postJson("/api/ai/start", 9305L, Map.of("input", "grant form"), 200);
        assertThat(fake.requests.get(0).userText())
                .contains("Relevant information from your knowledge base:\n- Org: Acme");
    }

    // ------------------------------------------------------------------ fill / suggest

    @Test
    void autoFillReturnsParsedResultsOrEmptyOnBadJson() throws Exception {
        fake.handler = r -> text("{\"f1\":{\"value\":\"Jane\",\"source\":\"kb\"}}");
        Map<String, Object> body = Map.of("formStructure", Map.of("sections", List.of(
                Map.of("title", "S", "fields", List.of(Map.of("id", "f1", "label", "Name", "type", "text"))))),
                "contextText", "Jane Doe lives here");

        JsonNode res = postJson("/api/ai/fill", 9401L, body, 200);
        assertThat(res.at("/results/f1/value").asText()).isEqualTo("Jane");
        assertThat(fake.requests.get(0).userText()).contains("Document context: Jane Doe lives here")
                .contains("\"id\":\"f1\"");

        fake.handler = r -> text("garbage");
        JsonNode empty = postJson("/api/ai/fill", 9401L, body, 200);
        assertThat(empty.get("results")).isEmpty();
    }

    @Test
    void suggestFieldGuardsAgainstInventedTypes() throws Exception {
        fake.handler = r -> text("{\"type\":\"email\",\"validation\":{\"regex\":\"x\"},\"reasoning\":\"r\"}");
        JsonNode ok = postJson("/api/ai/suggest-field", 9501L, Map.of("fieldLabel", "Email"), 200);
        assertThat(ok.get("type").asText()).isEqualTo("email");

        fake.handler = r -> text("{\"type\":\"hologram\"}");
        JsonNode fallback = postJson("/api/ai/suggest-field", 9501L, Map.of("fieldLabel", "Email"), 200);
        assertThat(fallback.get("type").asText()).isEqualTo("text");

        fake.handler = r -> text("nope");
        JsonNode err = postJson("/api/ai/suggest-field", 9501L, Map.of("fieldLabel", "Email"), 500);
        assertThat(err.get("error").asText()).isEqualTo("AI failed to generate a valid field suggestion.");
    }

    // ------------------------------------------------------------------ filler chat

    private Map<String, Object> fillerBody(String input) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("sessionId", "filler-" + UUID.randomUUID());
        body.put("input", input);
        body.put("formStructure", Map.of("sections", List.of(Map.of("title", "Contact", "fields", List.of(
                Map.of("id", "Full Name", "label", "Full Name", "type", "text", "required", true),
                Map.of("id", "Email", "label", "Email", "type", "email", "required", false))))));
        body.put("currentFormData", Map.of("Email", "a@b.c"));
        return body;
    }

    @Test
    void fillerChatGreetingAndFills() throws Exception {
        fake.handler = r -> text("{\"message\":\"Hi!\",\"fills\":{},\"nextQuestion\":true}");
        JsonNode greeting = postJson("/api/ai/filler-chat", 9601L, fillerBody(""), 200);
        assertThat(greeting.get("message").asText()).isEqualTo("Hi!");
        assertThat(greeting.get("fills")).isEmpty();
        assertThat(greeting.get("source").asText()).isEqualTo("user");
        assertThat(fake.requests.get(0).userText()).contains("This is the START of the conversation")
                .contains("Unfilled fields (1 total)");
        assertThat(fake.requests.get(0).tools()).isEmpty();

        fake.handler = r -> text("{\"message\":\"Thanks John\",\"fills\":{\"Full Name\":{\"value\":\"John\"},"
                + "\"Email\":\"j@x.org\"},\"nextQuestion\":false}");
        JsonNode res = postJson("/api/ai/filler-chat", 9601L, fillerBody("I'm John"), 200);
        assertThat(res.get("message").asText()).isEqualTo("Thanks John");
        assertThat(res.at("/fills/Full Name/value").asText()).isEqualTo("John");
        assertThat(res.at("/fills/Full Name/source").asText()).isEqualTo("user");
        assertThat(res.at("/fills/Email/value").asText()).isEqualTo("j@x.org");
        assertThat(res.get("nextQuestion").asBoolean()).isFalse();
    }

    @Test
    void fillerChatWithKnowledgeBaseToolCallRunsFollowUp() throws Exception {
        vectors.hits = List.of(new VectorStore.SearchHit("1", "Name: Jane Roe", "{}", 0.1f));
        fake.handler = r -> {
            if (r.userText().contains("Tool search results:")) {
                return text("{\"message\":\"Found you\",\"fills\":{\"Full Name\":{\"value\":\"Jane Roe\"}},"
                        + "\"nextQuestion\":true}");
            }
            return new ChatModelClient.ChatResult("",
                    List.of(call("search_knowledge_base", Map.of("query", "full name"))));
        };
        Map<String, Object> body = fillerBody("fill my name");
        body.put("useKnowledgeBase", true);

        JsonNode res = postJson("/api/ai/filler-chat", 9602L, body, 200);

        assertThat(res.get("message").asText()).isEqualTo("Found you");
        assertThat(res.at("/fills/Full Name/value").asText()).isEqualTo("Jane Roe");
        assertThat(res.at("/fills/Full Name/source").asText()).isEqualTo("kb");
        assertThat(res.get("source").asText()).isEqualTo("kb");
        assertThat(fake.requests).hasSize(2);
        assertThat(fake.requests.get(0).tools()).extracting(ChatModelClient.ToolSpec::name)
                .containsExactly("search_knowledge_base");
        assertThat(fake.requests.get(1).userText()).contains("Result 1: Name: Jane Roe");
    }

    // ------------------------------------------------------------------ documents

    @Test
    void chatWithDocWithoutFileReturns400() throws Exception {
        mockMvc.perform(multipart("/api/ai/chat-with-doc").param("input", "hi").header("Authorization", bearer(9701L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("No document uploaded"));
        mockMvc.perform(multipart("/api/ai/filler-chat-with-doc").header("Authorization", bearer(9701L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("No document uploaded"));
    }

    @Test
    void unsupportedUploadTypeIsRejected() throws Exception {
        MockMultipartFile exe = new MockMultipartFile("document", "evil.exe", "application/octet-stream", new byte[] {1});
        mockMvc.perform(multipart("/api/ai/chat-with-doc").file(exe).header("Authorization", bearer(9702L)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("Only PDF, Word")));
    }

    @Test
    void chatWithTextDocumentRoutesThroughIntentClassification() throws Exception {
        fake.handler = r -> text("{\"intent\":\"build_form\",\"reply\":\"From doc\",\"title\":\"Doc Form\","
                + "\"sections\":[{\"title\":\"A\",\"fields\":[{\"label\":\"Q1\",\"type\":\"text\"}]}]}");
        MockMultipartFile file = new MockMultipartFile("document", "form.txt", "text/plain", "Question one".getBytes());

        mockMvc.perform(multipart("/api/ai/chat-with-doc").file(file).param("input", "build from this")
                        .param("sessionId", "doc-1").header("Authorization", bearer(9703L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("From doc"))
                .andExpect(jsonPath("$.source").value("document"))
                .andExpect(jsonPath("$.actions[0].type").value("update_title"));
        assertThat(fake.requests.get(0).userText()).contains("Question one");
    }

    @Test
    void chatWithImageSendsImageToModelAndEditFlowUsesTools() throws Exception {
        fake.handler = r -> {
            if (r.userText().contains(CLASSIFY_MARK)) {
                return text("{\"intent\":\"edit_form\"}");
            }
            return new ChatModelClient.ChatResult("", List.of(call("update_field",
                    Map.of("fieldId", "Name", "value", "Jane"))));
        };
        MockMultipartFile image = new MockMultipartFile("document", "scan.png", "image/png", new byte[] {1, 2, 3});

        mockMvc.perform(multipart("/api/ai/chat-with-doc").file(image).param("input", "fill it")
                        .param("formContext", "{\"title\":\"F\",\"sections\":[{\"title\":\"S\",\"fields\":["
                                + "{\"label\":\"Name\",\"type\":\"text\"}]}]}")
                        .header("Authorization", bearer(9704L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("document"))
                .andExpect(jsonPath("$.actions[0].type").value("update_field"))
                .andExpect(jsonPath("$.actions[0].value").value("Jane"))
                .andExpect(jsonPath("$.message").value("Applied 1 change(s) from \"scan.png\"."));
        assertThat(fake.requests).hasSize(2);
        assertThat(fake.requests.get(0).images()).hasSize(1);
        assertThat(fake.requests.get(0).images().get(0).mimetype()).isEqualTo("image/png");
        assertThat(fake.requests.get(1).images()).hasSize(1);
        assertThat(fake.requests.get(1).tools()).hasSize(13);
    }

    @Test
    void fillerChatWithDocumentFillsFromDocument() throws Exception {
        fake.handler = r -> text("{\"message\":\"Got email\",\"fills\":{\"Email\":{\"value\":\"d@x.org\"}},"
                + "\"nextQuestion\":true}");
        MockMultipartFile file = new MockMultipartFile("document", "cv.txt", "text/plain", "email d@x.org".getBytes());

        mockMvc.perform(multipart("/api/ai/filler-chat-with-doc").file(file)
                        .param("sessionId", "fd-1")
                        .param("formStructure", "{\"sections\":[{\"title\":\"S\",\"fields\":[{\"id\":\"Email\",\"label\":\"Email\",\"type\":\"email\"}]}]}")
                        .param("currentFormData", "{}")
                        .header("Authorization", bearer(9705L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Got email"))
                .andExpect(jsonPath("$.source").value("document"))
                .andExpect(jsonPath("$.fills.Email.value").value("d@x.org"))
                .andExpect(jsonPath("$.fills.Email.source").value("document"))
                .andExpect(jsonPath("$.nextQuestion").value(true));
        assertThat(fake.requests.get(0).userText()).contains("email d@x.org").contains("Unfilled fields (1 remaining)");
    }
}
