package com.formbuilder.config;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Lazy Milvus client: created on first use so a missing Milvus server does not prevent startup.
 */
@Component
public class MilvusClientProvider {

    public static final String COLLECTION_NAME = "forms_knowledge_base";

    private final String address;
    private final String username;
    private final String password;
    private MilvusServiceClient client;

    public MilvusClientProvider(@Value("${app.milvus.address:localhost:19530}") String address,
                                @Value("${app.milvus.username:}") String username,
                                @Value("${app.milvus.password:}") String password) {
        this.address = StringUtils.hasText(address) ? address : "localhost:19530";
        this.username = username;
        this.password = password;
    }

    public String getAddress() {
        return address;
    }

    public synchronized MilvusServiceClient getClient() {
        if (client == null) {
            String host = address;
            int port = 19530;
            int idx = address.lastIndexOf(':');
            if (idx > 0) {
                host = address.substring(0, idx);
                port = Integer.parseInt(address.substring(idx + 1));
            }
            ConnectParam.Builder builder = ConnectParam.newBuilder()
                    .withHost(host)
                    .withPort(port)
                    .withConnectTimeout(10, TimeUnit.SECONDS);
            if (StringUtils.hasText(username)) {
                builder.withAuthorization(username, password == null ? "" : password);
            }
            client = new MilvusServiceClient(builder.build());
        }
        return client;
    }

    @PreDestroy
    public synchronized void close() {
        if (client != null) {
            try {
                client.close();
            } catch (Exception ignored) {
                // shutting down
            }
            client = null;
        }
    }
}
