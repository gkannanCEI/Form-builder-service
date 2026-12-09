package com.formbuilder.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Gemini (<code>gemini-2.5-pro</code>) chat client over the REST <code>generateContent</code> API with
 * function calling, multimodal inline images and all safety categories set to BLOCK_NONE.
 */
@Component
public class GeminiChatModelClient implements ChatModelClient {

    static final List<String> SAFETY_CATEGORIES = List.of(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT");

    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String model;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public GeminiChatModelClient(ObjectMapper objectMapper,
                                 @Value("${app.gemini.api-key:}") String apiKey,
                                 @Value("${app.gemini.chat-model:gemini-2.5-pro}") String model,
                                 @Value("${app.gemini.base-url:https://generativelanguage.googleapis.com/v1beta}") String baseUrl) {
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
    }

    /** Builds the <code>generateContent</code> request body (visible for tests). */
    ObjectNode buildRequestBody(ChatRequest request) {
        ObjectNode body = objectMapper.createObjectNode();
        if (StringUtils.hasText(request.systemPrompt())) {
            body.putObject("systemInstruction").putArray("parts").addObject().put("text", request.systemPrompt());
        }
        ObjectNode content = objectMapper.createObjectNode();
        content.put("role", "user");
        ArrayNode parts = content.putArray("parts");
        parts.addObject().put("text", request.userText());
        for (ImagePart img : request.images()) {
            ObjectNode inline = parts.addObject().putObject("inlineData");
            inline.put("mimeType", img.mimetype());
            inline.put("data", img.base64());
        }
        body.putArray("contents").add(content);

        if (!request.tools().isEmpty()) {
            ArrayNode declarations = body.putArray("tools").addObject().putArray("functionDeclarations");
            for (ToolSpec tool : request.tools()) {
                ObjectNode decl = declarations.addObject();
                decl.put("name", tool.name());
                decl.put("description", tool.description());
                decl.set("parameters", tool.parameters());
            }
        }
        body.putObject("generationConfig").put("temperature", request.temperature());
        ArrayNode safety = body.putArray("safetySettings");
        for (String category : SAFETY_CATEGORIES) {
            ObjectNode s = safety.addObject();
            s.put("category", category);
            s.put("threshold", "BLOCK_NONE");
        }
        return body;
    }

    /** Extracts text and function calls from a <code>generateContent</code> response (visible for tests). */
    ChatResult parseResponse(JsonNode root) {
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                if (part.hasNonNull("text")) {
                    text.append(part.get("text").asText());
                }
                JsonNode call = part.get("functionCall");
                if (call != null && call.hasNonNull("name")) {
                    JsonNode args = call.get("args");
                    calls.add(new ToolCall(call.get("name").asText(),
                            args == null || args.isNull() ? objectMapper.createObjectNode() : args));
                }
            }
        }
        return new ChatResult(text.toString(), calls);
    }

    @Override
    public ChatResult chat(ChatRequest request) {
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("GOOGLE_API_KEY is not configured in environment variables");
        }
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl + "/models/" + model + ":generateContent"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(buildRequestBody(request))))
                    .build();
            HttpResponse<String> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Gemini request failed with status " + response.statusCode() + ": "
                        + response.body());
            }
            return parseResponse(objectMapper.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Gemini request interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }
}
