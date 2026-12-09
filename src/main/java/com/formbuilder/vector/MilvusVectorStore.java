package com.formbuilder.vector;

import com.formbuilder.ai.EmbeddingService;
import com.formbuilder.config.MilvusClientProvider;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.SearchResults;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.response.SearchResultsWrapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Milvus-backed {@link VectorStore} (collection forms_knowledge_base, 3072-dim FloatVector, IVF_FLAT / L2). */
@Component
public class MilvusVectorStore implements VectorStore {

    private static final Logger log = LoggerFactory.getLogger(MilvusVectorStore.class);
    private static final String COLLECTION = MilvusClientProvider.COLLECTION_NAME;
    private static final int MAX_CONTENT = 65535;
    private static final Gson GSON = new Gson();

    private final MilvusClientProvider provider;
    private final EmbeddingService embeddings;
    private final boolean enabled;

    public MilvusVectorStore(MilvusClientProvider provider, EmbeddingService embeddings,
                             @Value("${app.milvus.enabled:true}") boolean enabled) {
        this.provider = provider;
        this.embeddings = embeddings;
        this.enabled = enabled;
    }

    @Override
    public void upsert(String kbId, String content, Map<String, Object> metadata) {
        if (!enabled) {
            log.info("Milvus disabled, skipping indexing of {}", kbId);
            return;
        }
        try {
            log.info("Starting Milvus indexing for {}...", kbId);
            MilvusServiceClient client = provider.getClient();

            // Ensure collection is loaded (errors are not fatal)
            try {
                client.loadCollection(LoadCollectionParam.newBuilder()
                        .withCollectionName(COLLECTION).withSyncLoad(true).build());
            } catch (Exception loadError) {
                log.info("Collection already loaded or load error: {}", loadError.getMessage());
            }

            List<Float> vector = embeddings.generateEmbedding(content);
            log.info("Generated vector with {} dimensions", vector.size());

            // Delete existing entry, if any
            try {
                client.delete(DeleteParam.newBuilder().withCollectionName(COLLECTION)
                        .withExpr(kbIdFilter(kbId)).build());
            } catch (Exception deleteError) {
                log.info("No existing entry to delete or delete error: {}", deleteError.getMessage());
            }

            JsonObject json = GSON.toJsonTree(metadata == null ? Map.of() : metadata).getAsJsonObject();
            String truncated = content.length() > MAX_CONTENT ? content.substring(0, MAX_CONTENT) : content;
            List<InsertParam.Field> fields = new ArrayList<>();
            fields.add(new InsertParam.Field("kb_id", List.of(kbId)));
            fields.add(new InsertParam.Field("vector", List.of(vector)));
            fields.add(new InsertParam.Field("content", List.of(truncated)));
            fields.add(new InsertParam.Field("metadata", List.of(json)));
            R<?> insert = client.insert(InsertParam.newBuilder().withCollectionName(COLLECTION)
                    .withFields(fields).build());
            check(insert, "insert");

            check(client.flush(FlushParam.newBuilder().addCollectionName(COLLECTION).build()), "flush");
            log.info("Successfully indexed item {} in Milvus", kbId);
        } catch (RuntimeException e) {
            log.error("Error indexing in Milvus: {}", e.getMessage());
            throw e;
        }
    }

    @Override
    public void remove(String kbId) {
        if (!enabled) {
            return;
        }
        try {
            R<?> response = provider.getClient().delete(DeleteParam.newBuilder()
                    .withCollectionName(COLLECTION).withExpr(kbIdFilter(kbId)).build());
            check(response, "delete");
            log.info("Removed item {} from Milvus", kbId);
        } catch (Exception e) {
            log.error("Error removing from Milvus: {}", e.getMessage());
        }
    }

    @Override
    public List<SearchHit> search(String query, Long userId, int limit) {
        if (!enabled) {
            return List.of();
        }
        try {
            List<Float> vector = embeddings.generateEmbedding(query);
            R<SearchResults> response = provider.getClient().search(SearchParam.newBuilder()
                    .withCollectionName(COLLECTION)
                    .withMetricType(MetricType.L2)
                    .withVectorFieldName("vector")
                    .withVectors(List.of(vector))
                    .withExpr("metadata[\"userId\"] == " + userId)
                    .withOutFields(List.of("content", "metadata", "kb_id"))
                    .withTopK(limit)
                    .withParams("{\"nprobe\":16}")
                    .build());
            check(response, "search");

            SearchResultsWrapper wrapper = new SearchResultsWrapper(response.getData().getResults());
            List<SearchResultsWrapper.IdScore> scores = wrapper.getIDScore(0);
            List<?> contents = wrapper.getFieldData("content", 0);
            List<?> metadata = wrapper.getFieldData("metadata", 0);
            List<?> kbIds = wrapper.getFieldData("kb_id", 0);
            List<SearchHit> hits = new ArrayList<>();
            for (int i = 0; i < scores.size(); i++) {
                hits.add(new SearchHit(at(kbIds, i), at(contents, i), at(metadata, i), scores.get(i).getScore()));
            }
            return hits;
        } catch (Exception e) {
            log.error("Error searching Milvus: {}", e.getMessage());
            return List.of();
        }
    }

    private static String at(List<?> values, int i) {
        return values != null && i < values.size() && values.get(i) != null ? String.valueOf(values.get(i)) : null;
    }

    private static String kbIdFilter(String kbId) {
        return "kb_id == \"" + kbId.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void check(R<?> response, String operation) {
        if (response.getStatus() == null || response.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("Milvus " + operation + " failed: " + response.getMessage());
        }
    }
}
