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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** Gemini text embeddings (<code>gemini-embedding-2</code>, 3072 dimensions). */
@Service
public class EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingService.class);

    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String model;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public EmbeddingService(ObjectMapper objectMapper,
                            @Value("${app.gemini.api-key:}") String apiKey,
                            @Value("${app.gemini.embedding-model:gemini-embedding-2}") String model,
                            @Value("${app.gemini.base-url:https://generativelanguage.googleapis.com/v1beta}") String baseUrl) {
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
    }

    /** Generates the embedding vector for the text; throws when the API key is missing or the call fails. */
    public List<Float> generateEmbedding(String text) {
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("Gemini API key is not configured (GOOGLE_API_KEY / GEMINI_API_KEY)");
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", "models/" + model);
            ObjectNode part = objectMapper.createObjectNode();
            part.put("text", text);
            body.putObject("content").putArray("parts").add(part);

            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/models/" + model + ":embedContent"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Embedding request failed with status " + response.statusCode() + ": "
                        + response.body());
            }
            JsonNode values = objectMapper.readTree(response.body()).path("embedding").path("values");
            if (!(values instanceof ArrayNode) || values.isEmpty()) {
                throw new IOException("Embedding response contained no values");
            }
            List<Float> vector = new ArrayList<>(values.size());
            for (JsonNode v : values) {
                vector.add((float) v.asDouble());
            }
            return vector;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Embedding generation interrupted", e);
        } catch (IOException e) {
            log.error("Error generating embedding: {}", e.getMessage());
            throw new IllegalStateException(e.getMessage(), e);
        }
    }
}
