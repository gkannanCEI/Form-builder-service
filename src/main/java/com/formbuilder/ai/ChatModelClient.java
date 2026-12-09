package com.formbuilder.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/**
 * Abstraction over the chat model (the <code>ChatGoogleGenerativeAI</code> of the Node app).
 * The production implementation calls Gemini; tests plug in a fake so no credentials are needed.
 */
public interface ChatModelClient {

    /** An inline image (base64 payload) attached to the user message. */
    record ImagePart(String mimetype, String base64) {
    }

    /** A function-calling tool declaration (name, description and JSON-schema parameters). */
    record ToolSpec(String name, String description, ObjectNode parameters) {
    }

    /** A tool call requested by the model. */
    record ToolCall(String name, JsonNode args) {
    }

    /**
     * One model invocation: an optional system prompt, the user message text, optional images and
     * optional tools bound to the model.
     */
    record ChatRequest(String systemPrompt, String userText, List<ImagePart> images, List<ToolSpec> tools,
                       double temperature) {
        public ChatRequest {
            if (userText == null) userText = "";
            if (images == null) images = List.of();
            if (tools == null) tools = List.of();
        }

        public static ChatRequest text(String systemPrompt, String userText, double temperature) {
            return new ChatRequest(systemPrompt, userText, List.of(), List.of(), temperature);
        }
    }

    /** The model reply: text content and any tool calls. */
    record ChatResult(String content, List<ToolCall> toolCalls) {
        public ChatResult {
            if (content == null) content = "";
            if (toolCalls == null) toolCalls = List.of();
        }

        public static ChatResult ofText(String content) {
            return new ChatResult(content, List.of());
        }
    }

    ChatResult chat(ChatRequest request);
}
