package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.security.JwtService;
import com.formbuilder.vector.VectorStore;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
@Import(KnowledgeBaseControllerTest.FakeVectorConfig.class)
class KnowledgeBaseControllerTest {

    /** In-memory fake recording calls; can be told to fail on upsert (Milvus unreachable). */
    static class FakeVectorStore implements VectorStore {
        final List<String> upserts = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> metadata = new CopyOnWriteArrayList<>();
        final List<String> contents = new CopyOnWriteArrayList<>();
        final List<String> removed = new CopyOnWriteArrayList<>();
        volatile boolean failing;

        @Override
        public void upsert(String kbId, String content, Map<String, Object> md) {
            if (failing) {
                throw new IllegalStateException("Milvus unreachable");
            }
            upserts.add(kbId);
            contents.add(content);
            metadata.add(md);
        }

        @Override
        public void remove(String kbId) {
            removed.add(kbId);
        }

        @Override
        public List<SearchHit> search(String query, Long userId, int limit) {
            return new ArrayList<>();
        }

        void reset() {
            upserts.clear();
            metadata.clear();
            contents.clear();
            removed.clear();
            failing = false;
        }
    }

    @TestConfiguration
    static class FakeVectorConfig {
        @Bean
        @Primary
        FakeVectorStore fakeVectorStore() {
            return new FakeVectorStore();
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private FakeVectorStore fake;

    @BeforeEach
    void resetFake() {
        fake.reset();
    }

    private String bearer(long userId) {
        return "Bearer " + jwtService.generateToken(userId, "user");
    }

    private String createItem(long userId, String key, String value) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("key", key, "value", value));
        String res = mockMvc.perform(post("/api/kb").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Authorization", bearer(userId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(res).get("id").asText();
    }

    @Test
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/kb")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/kb").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void createIndexesAndListIsScopedToUser() throws Exception {
        String id = createItem(7001L, "Address", "1 Main St");
        assertThat(fake.upserts).containsExactly(id);
        assertThat(fake.contents).containsExactly("Address: 1 Main St");
        assertThat(fake.metadata.get(0)).containsEntry("userId", 7001L).containsEntry("key", "Address");

        mockMvc.perform(get("/api/kb").header("Authorization", bearer(7001L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].key").value("Address"))
                .andExpect(jsonPath("$[0].type").value("manual"));
        mockMvc.perform(get("/api/kb").header("Authorization", bearer(7002L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void createWithMissingFieldsReturns500() throws Exception {
        mockMvc.perform(post("/api/kb").contentType(MediaType.APPLICATION_JSON).content("{\"key\":\"k\"}")
                        .header("Authorization", bearer(7003L)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void updateReindexesAndIsOwnerScoped() throws Exception {
        String id = createItem(7010L, "k", "v");
        fake.reset();
        String body = objectMapper.writeValueAsString(Map.of("key", "k2", "value", "v2"));

        mockMvc.perform(put("/api/kb/" + id).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Authorization", bearer(7011L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Item not found"));
        assertThat(fake.upserts).isEmpty();

        mockMvc.perform(put("/api/kb/" + id).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Authorization", bearer(7010L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("k2"))
                .andExpect(jsonPath("$.value").value("v2"));
        assertThat(fake.contents).containsExactly("k2: v2");
    }

    @Test
    void deleteRemovesFromDbAndVectorStore() throws Exception {
        String id = createItem(7020L, "k", "v");

        mockMvc.perform(delete("/api/kb/" + id).header("Authorization", bearer(7021L)))
                .andExpect(status().isNotFound());
        assertThat(fake.removed).isEmpty();

        mockMvc.perform(delete("/api/kb/" + id).header("Authorization", bearer(7020L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Item deleted"));
        assertThat(fake.removed).containsExactly(id);
        mockMvc.perform(get("/api/kb").header("Authorization", bearer(7020L)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void uploadExtractsTextAndIndexes() throws Exception {
        MockMultipartFile file = new MockMultipartFile("document", "notes.txt", "text/plain",
                "some knowledge".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/kb/upload").file(file).header("Authorization", bearer(7030L)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.key").value("notes.txt"))
                .andExpect(jsonPath("$.value").value("some knowledge"))
                .andExpect(jsonPath("$.type").value("document"))
                .andExpect(jsonPath("$.fileName").value("notes.txt"))
                .andExpect(jsonPath("$.fileSize").value(14))
                .andExpect(jsonPath("$.userId").value(7030));
        assertThat(fake.contents).containsExactly("notes.txt: some knowledge");
    }

    @Test
    void uploadValidation() throws Exception {
        mockMvc.perform(multipart("/api/kb/upload").header("Authorization", bearer(7040L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("No file uploaded"));

        MockMultipartFile exe = new MockMultipartFile("document", "evil.exe", "application/octet-stream", new byte[] {1});
        mockMvc.perform(multipart("/api/kb/upload").file(exe).header("Authorization", bearer(7040L)))
                .andExpect(status().isInternalServerError());

        MockMultipartFile empty = new MockMultipartFile("document", "empty.txt", "text/plain", "   ".getBytes());
        mockMvc.perform(multipart("/api/kb/upload").file(empty).header("Authorization", bearer(7040L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("No text could be extracted")));

        MockMultipartFile bad = new MockMultipartFile("document", "bad.pdf", "application/pdf", "nope".getBytes());
        mockMvc.perform(multipart("/api/kb/upload").file(bad).header("Authorization", bearer(7040L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("corrupted")));
    }

    @Test
    void databaseOperationsWorkWhenVectorStoreFails() throws Exception {
        fake.failing = true;
        String id = createItem(7050L, "k", "v");
        assertThat(id).isNotBlank();

        MockMultipartFile file = new MockMultipartFile("document", "a.md", "text/markdown", "# hi".getBytes());
        mockMvc.perform(multipart("/api/kb/upload").file(file).header("Authorization", bearer(7050L)))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/kb").header("Authorization", bearer(7050L)))
                .andExpect(jsonPath("$.length()").value(2));
    }
}
