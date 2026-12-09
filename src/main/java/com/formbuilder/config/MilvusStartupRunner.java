package com.formbuilder.config;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DataType;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.index.CreateIndexParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Initializes the Milvus collection at startup. Non-fatal: if Milvus is unavailable the
 * application keeps running with vector search disabled.
 */
@Component
@ConditionalOnProperty(name = "app.milvus.enabled", havingValue = "true", matchIfMissing = true)
public class MilvusStartupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(MilvusStartupRunner.class);

    private static final int VECTOR_DIM = 3072;

    private final MilvusClientProvider provider;

    public MilvusStartupRunner(MilvusClientProvider provider) {
        this.provider = provider;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            initMilvus();
            log.info("Milvus initialized successfully");
        } catch (Throwable e) {
            log.warn("Milvus unavailable - vector search features will be disabled ({}).", e.getMessage());
            log.warn("To enable, start Milvus at {}", provider.getAddress());
            log.warn("Docker: docker run -d --name milvus-standalone -p 19530:19530 -p 9091:9091 "
                    + "milvusdb/milvus:v2.4.0 standalone");
        }
    }

    void initMilvus() {
        MilvusServiceClient client = provider.getClient();
        String collection = MilvusClientProvider.COLLECTION_NAME;

        R<Boolean> has = client.hasCollection(
                HasCollectionParam.newBuilder().withCollectionName(collection).build());
        check(has, "hasCollection");

        if (Boolean.TRUE.equals(has.getData())) {
            log.info("Collection {} already exists, skipping creation.", collection);
            check(client.loadCollection(LoadCollectionParam.newBuilder()
                    .withCollectionName(collection).withSyncLoad(true).build()), "loadCollection");
            log.info("Milvus collection loaded.");
            return;
        }

        log.info("Creating Milvus collection: {}", collection);
        CreateCollectionParam create = CreateCollectionParam.newBuilder()
                .withCollectionName(collection)
                .addFieldType(FieldType.newBuilder()
                        .withName("id").withDescription("ID of the entry")
                        .withDataType(DataType.Int64).withPrimaryKey(true).withAutoID(true).build())
                .addFieldType(FieldType.newBuilder()
                        .withName("kb_id").withDescription("PostgreSQL ID")
                        .withDataType(DataType.VarChar).withMaxLength(36).build())
                .addFieldType(FieldType.newBuilder()
                        .withName("vector").withDescription("Vector embedding")
                        .withDataType(DataType.FloatVector).withDimension(VECTOR_DIM).build())
                .addFieldType(FieldType.newBuilder()
                        .withName("content").withDescription("Text content")
                        .withDataType(DataType.VarChar).withMaxLength(65535).build())
                .addFieldType(FieldType.newBuilder()
                        .withName("metadata").withDescription("JSON metadata")
                        .withDataType(DataType.JSON).build())
                .build();
        check(client.createCollection(create), "createCollection");

        check(client.createIndex(CreateIndexParam.newBuilder()
                .withCollectionName(collection)
                .withFieldName("vector")
                .withIndexName("vector_index")
                .withIndexType(IndexType.IVF_FLAT)
                .withMetricType(MetricType.L2)
                .withExtraParam("{\"nlist\":1024}")
                .withSyncMode(Boolean.TRUE)
                .build()), "createIndex");

        check(client.loadCollection(LoadCollectionParam.newBuilder()
                .withCollectionName(collection).withSyncLoad(true).build()), "loadCollection");

        log.info("Milvus collection created and loaded.");
    }

    private static void check(R<?> response, String operation) {
        if (response.getStatus() == null || response.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException("Milvus " + operation + " failed: " + response.getMessage());
        }
    }
}
