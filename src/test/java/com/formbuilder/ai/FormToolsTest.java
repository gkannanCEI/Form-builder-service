package com.formbuilder.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.ai.ChatModelClient.ChatRequest;
import com.formbuilder.ai.ChatModelClient.ChatResult;
import com.formbuilder.ai.ChatModelClient.ToolCall;
import com.formbuilder.ai.ChatModelClient.ToolSpec;
import com.formbuilder.service.FieldTypes;
import com.formbuilder.vector.VectorStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FormToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(Object o) {
        return mapper.valueToTree(o);
    }

    @Test
    void declaresThirteenFormToolsAndSeparateKnowledgeBaseTool() {
        assertThat(FormTools.toolNames()).containsExactly("add_field", "add_section", "remove_field",
                "remove_section", "update_field_options", "update_field", "update_section_title", "update_title",
                "update_description", "set_field_validation", "add_process_rule", "add_page_rule",
                "add_override_code");
        assertThat(FormTools.ALL_FORM_TOOLS).hasSize(13);
        assertThat(FormTools.KB_SEARCH_TOOL.name()).isEqualTo("search_knowledge_base");
        assertThat(FormTools.toolNames()).doesNotContain("search_knowledge_base");
    }

    @Test
    void addFieldSchemaUsesCanonicalFieldTypes() {
        ToolSpec addField = FormTools.ALL_FORM_TOOLS.get(0);
        JsonNode fieldType = addField.parameters().get("properties").get("fieldType");
        List<String> allowed = new ArrayList<>();
        fieldType.get("enum").forEach(n -> allowed.add(n.asText()));
        assertThat(allowed).isEqualTo(FieldTypes.ALL);
        assertThat(addField.parameters().get("required").toString()).contains("label").contains("fieldType");
    }

    @Test
    void toolCallsAreConvertedToClientActions() {
        List<ObjectNode> actions = FormTools.executeToolCalls(List.of(
                new ToolCall("add_field", json(Map.of("label", "Full Name", "fieldType", "text", "sectionIndex", 1))),
                new ToolCall("add_section", json(Map.of("title", "Contact"))),
                new ToolCall("unknown_tool", json(Map.of("x", 1))),
                new ToolCall("remove_section", json(Map.of("sectionIndex", 2)))));

        assertThat(actions).hasSize(3);
        assertThat(actions.get(0).get("type").asText()).isEqualTo("add_field");
        assertThat(actions.get(0).get("label").asText()).isEqualTo("Full Name");
        assertThat(actions.get(0).get("fieldType").asText()).isEqualTo("text");
        assertThat(actions.get(0).get("sectionIndex").asInt()).isEqualTo(1);
        assertThat(actions.get(1).toString()).isEqualTo("{\"type\":\"add_section\",\"title\":\"Contact\"}");
        assertThat(actions.get(2).get("type").asText()).isEqualTo("remove_section");
        assertThat(actions.get(2).get("sectionIndex").asInt()).isEqualTo(2);
    }

    @Test
    void nullOrEmptyToolCallsGiveNoActions() {
        assertThat(FormTools.executeToolCalls(null)).isEmpty();
        assertThat(FormTools.executeToolCalls(List.of())).isEmpty();
    }

    @Test
    void missingRequiredArgumentFailsLikeSchemaValidation() {
        assertThatThrownBy(() -> FormTools.executeToolCalls(List.of(
                new ToolCall("add_field", json(Map.of("label", "No type"))))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("add_field")
                .hasMessageContaining("fieldType");
    }

    @Test
    void knowledgeBaseSearchFormatsResults() {
        VectorStore store = new StubStore(List.of(
                new VectorStore.SearchHit("1", "Name: Jane", "{}", 0.1f),
                new VectorStore.SearchHit("2", "Email: j@x.org", "{}", 0.2f)), false);
        String result = FormTools.searchKnowledgeBase(store, json(Map.of("query", "name")), 5L);
        assertThat(result).isEqualTo(
                "Found 2 relevant item(s) in knowledge base:\n\nResult 1: Name: Jane\n\nResult 2: Email: j@x.org");
    }

    @Test
    void knowledgeBaseSearchHandlesEmptyMissingUserAndErrors() {
        assertThat(FormTools.searchKnowledgeBase(new StubStore(List.of(), false), json(Map.of("query", "zzz")), 5L))
                .isEqualTo("No relevant information found in knowledge base for query: \"zzz\"");
        assertThat(FormTools.searchKnowledgeBase(new StubStore(List.of(), false), json(Map.of("query", "q")), null))
                .isEqualTo("Error: User ID not provided for knowledge base search.");
        assertThat(FormTools.searchKnowledgeBase(new StubStore(List.of(), true), json(Map.of("query", "q")), 5L))
                .startsWith("Error searching knowledge base: ");
    }

    @Test
    void geminiRequestBodyDisablesAllSafetyFiltersAndCarriesToolsAndImages() {
        GeminiChatModelClient client = new GeminiChatModelClient(mapper, "k", "gemini-2.5-pro", "http://localhost");
        ObjectNode body = client.buildRequestBody(new ChatRequest("sys", "hello",
                List.of(new ChatModelClient.ImagePart("image/png", "QUJD")), FormTools.ALL_FORM_TOOLS, 0.2));

        assertThat(body.get("safetySettings")).hasSize(4);
        body.get("safetySettings").forEach(s -> assertThat(s.get("threshold").asText()).isEqualTo("BLOCK_NONE"));
        assertThat(body.at("/systemInstruction/parts/0/text").asText()).isEqualTo("sys");
        assertThat(body.at("/contents/0/parts/0/text").asText()).isEqualTo("hello");
        assertThat(body.at("/contents/0/parts/1/inlineData/mimeType").asText()).isEqualTo("image/png");
        assertThat(body.at("/tools/0/functionDeclarations")).hasSize(13);
        assertThat(body.at("/generationConfig/temperature").asDouble()).isEqualTo(0.2);
    }

    @Test
    void geminiResponseParsingExtractsTextAndFunctionCalls() throws Exception {
        GeminiChatModelClient client = new GeminiChatModelClient(mapper, "k", "gemini-2.5-pro", "http://localhost");
        JsonNode root = mapper.readTree("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Done\"},"
                + "{\"functionCall\":{\"name\":\"add_section\",\"args\":{\"title\":\"X\"}}}]}}]}");
        ChatResult result = client.parseResponse(root);
        assertThat(result.content()).isEqualTo("Done");
        assertThat(result.toolCalls()).hasSize(1);
        assertThat(result.toolCalls().get(0).name()).isEqualTo("add_section");
        assertThat(result.toolCalls().get(0).args().get("title").asText()).isEqualTo("X");
    }

    @Test
    void geminiClientWithoutApiKeyFails() {
        GeminiChatModelClient client = new GeminiChatModelClient(mapper, "", "gemini-2.5-pro", "http://localhost");
        assertThatThrownBy(() -> client.chat(ChatRequest.text(null, "hi", 0.7)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GOOGLE_API_KEY");
    }

    private static final class StubStore implements VectorStore {
        private final List<SearchHit> hits;
        private final boolean failing;

        StubStore(List<SearchHit> hits, boolean failing) {
            this.hits = hits;
            this.failing = failing;
        }

        @Override
        public void upsert(String kbId, String content, Map<String, Object> metadata) {
        }

        @Override
        public void remove(String kbId) {
        }

        @Override
        public List<SearchHit> search(String query, Long userId, int limit) {
            if (failing) {
                throw new IllegalStateException("boom");
            }
            return hits;
        }
    }
}
