package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.formbuilder.security.JwtService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FileUploadControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JwtService jwtService;
    @Value("${app.uploads-dir}")
    private String uploadsDir;

    @Test
    void uploadRequiresAuthentication() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain", "hi".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/files/upload").file(file))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void uploadStoresFileUnderUploadsAndExtractsText() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "my notes.txt", "text/plain",
                "hello world".getBytes(StandardCharsets.UTF_8));
        String token = jwtService.generateToken(5L, "user");

        mockMvc.perform(multipart("/api/files/upload").file(file)
                        .param("fieldId", "f 1").param("userId", "7")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.file.name").value("my notes.txt"))
                .andExpect(jsonPath("$.file.size").value(11))
                .andExpect(jsonPath("$.file.type").value(".txt"))
                .andExpect(jsonPath("$.file.extractedText").value("hello world"))
                .andExpect(jsonPath("$.file.path").value(
                        org.hamcrest.Matchers.matchesPattern("uploads/submissions/f_1_7_\\d+-\\d+_my_notes\\.txt")));

        try (var files = Files.list(Paths.get(uploadsDir, "submissions"))) {
            assertThat(files.map(Path::getFileName).map(Path::toString))
                    .anyMatch(n -> n.startsWith("f_1_7_") && n.endsWith("_my_notes.txt"));
        }
    }

    @Test
    void uploadRejectsMissingFileAndInvalidType() throws Exception {
        String token = jwtService.generateToken(5L, "user");

        mockMvc.perform(multipart("/api/files/upload").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("No file uploaded"));

        MockMultipartFile exe = new MockMultipartFile("file", "evil.exe", "application/octet-stream", new byte[] {1, 2});
        mockMvc.perform(multipart("/api/files/upload").file(exe).header("Authorization", "Bearer " + token))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(
                        "Invalid file type. Allowed: PDF, DOC, DOCX, TXT, Images (JPG, PNG, GIF, BMP), HTML, MD, JSON"));
    }
}
