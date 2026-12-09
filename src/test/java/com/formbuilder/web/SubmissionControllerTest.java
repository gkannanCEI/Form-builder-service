package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.GrantsTestSchema;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.security.JwtService;
import jakarta.persistence.EntityManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SubmissionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private FormRepository formRepository;

    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @Value("${app.uploads-dir}")
    private String uploadsDir;

    @BeforeEach
    void setup() {
        GrantsTestSchema.ensure(grantsEmf);
    }

    private String bearer(long userId) {
        return "Bearer " + jwtService.generateToken(userId, "user");
    }

    /** Creates a form with a required text field and a file upload field; returns [formId, nameFieldId, fileFieldId]. */
    private String[] createForm(long userId, boolean publish, List<Map<String, Object>> rules) throws Exception {
        Map<String, Object> structure = Map.of("sections", List.of(Map.of(
                "title", "Applicant",
                "fields", List.of(
                        Map.of("label", "Name", "type", "text", "required", true),
                        Map.of("label", "Document", "type", "file_upload")))));
        Map<String, Object> req = new HashMap<>();
        req.put("title", "Sub Form " + UUID.randomUUID());
        req.put("structure", structure);
        if (rules != null) req.put("validationRules", rules);

        String res = mockMvc.perform(post("/api/forms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(userId))
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode form = objectMapper.readTree(res);
        String formId = form.get("id").asText();
        JsonNode fields = form.get("structure").get("sections").get(0).get("fields");

        if (publish) {
            Form entity = formRepository.findById(UUID.fromString(formId)).orElseThrow();
            entity.setStatus("published");
            formRepository.save(entity);
        }
        return new String[] {formId, fields.get(0).get("id").asText(), fields.get(1).get("id").asText()};
    }

    private String submissionBody(String formId, Map<String, Object> data) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("formId", formId);
        body.put("data", data);
        return objectMapper.writeValueAsString(body);
    }

    @Test
    void submitRejectsMissingFormUnpublishedAndInvalidData() throws Exception {
        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(UUID.randomUUID().toString(), Map.of())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Form not found"));

        String[] draft = createForm(8001L, false, null);
        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(draft[0], Map.of(draft[1], "Alice"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("This form is not yet published and cannot accept submissions"));

        String[] published = createForm(8001L, true, null);
        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(published[0], Map.of())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors['" + published[1] + "']").value("Name is required"));
    }

    @Test
    void processRulesBlockSubmissionWithRuleEngineErrors() throws Exception {
        String[] ids = createForm(8002L, true, null);
        Form form = formRepository.findById(UUID.fromString(ids[0])).orElseThrow();
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", "rule1");
        rule.put("field", ids[1]);
        rule.put("operator", "equals");
        rule.put("value", "Bob");
        rule.put("message", "Name must be Bob");
        rule.put("severity", "error");
        form.setValidationRules(List.of(rule));
        formRepository.save(form);

        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(ids[0], Map.of(ids[1], "Alice"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Process validation failed"))
                .andExpect(jsonPath("$.processErrors[0].ruleId").value("rule1"))
                .andExpect(jsonPath("$.processErrors[0].message").value("Name must be Bob"))
                .andExpect(jsonPath("$.processErrors[0].severity").value("error"));

        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(ids[0], Map.of(ids[1], "Bob"))))
                .andExpect(status().isCreated());
    }

    @Test
    void anonymousSubmitAllowedAndListRequiresOwnerJwt() throws Exception {
        String[] ids = createForm(8003L, true, null);

        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(ids[0], Map.of(ids[1], "Anon"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.userId").isEmpty())
                .andExpect(jsonPath("$.formId").value(ids[0]));

        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", bearer(9100L))
                        .content(submissionBody(ids[0], Map.of(ids[1], "Logged in"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(9100));

        mockMvc.perform(get("/api/submissions/" + ids[0]))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/submissions/" + ids[0]).header("Authorization", bearer(9999L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Unauthorized"));

        mockMvc.perform(get("/api/submissions/" + UUID.randomUUID()).header("Authorization", bearer(8003L)))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/submissions/" + ids[0]).header("Authorization", bearer(8003L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].data").isMap());
    }

    @Test
    void exportReturnsZipWithXlsxAndUploadedFiles() throws Exception {
        long owner = 8004L;
        String[] ids = createForm(owner, true, null);

        Path dir = Paths.get(uploadsDir, "submissions").toAbsolutePath().normalize();
        Files.createDirectories(dir);
        String storedName = "file_" + UUID.randomUUID() + "_resume.txt";
        Files.writeString(dir.resolve(storedName), "resume content", StandardCharsets.UTF_8);

        Map<String, Object> file = new LinkedHashMap<>();
        file.put("path", "uploads/submissions/" + storedName);
        file.put("name", "resume.txt");
        file.put("size", 14);
        file.put("type", ".txt");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put(ids[1], "Alice");
        data.put(ids[2], file);
        mockMvc.perform(post("/api/submissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submissionBody(ids[0], data)))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/submissions/export/" + ids[0]))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/submissions/export/" + ids[0]).header("Authorization", bearer(1L)))
                .andExpect(status().isForbidden());

        byte[] zipBytes = mockMvc.perform(get("/api/submissions/export/" + ids[0])
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.startsWith("attachment; filename=\"export_Sub_Form_")))
                .andReturn().getResponse().getContentAsByteArray();

        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                zin.transferTo(out);
                entries.put(entry.getName(), out.toByteArray());
            }
        }

        assertThat(entries).containsKey("Submissions_Report.xlsx");
        assertThat(entries).containsKey("uploaded_documents/" + storedName);
        assertThat(new String(entries.get("uploaded_documents/" + storedName), StandardCharsets.UTF_8))
                .isEqualTo("resume content");

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(entries.get("Submissions_Report.xlsx")))) {
            Sheet sheet = wb.getSheet("Submissions");
            assertThat(sheet).isNotNull();
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Submission ID");
            assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("Timestamp");
            assertThat(sheet.getRow(0).getCell(2).getStringCellValue()).isEqualTo("Applicant - Name");
            assertThat(sheet.getRow(0).getCell(3).getStringCellValue()).isEqualTo("Applicant - Document");
            assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("Alice");
            assertThat(sheet.getRow(1).getCell(3).getStringCellValue())
                    .isEqualTo("resume.txt [Stored as: " + storedName + "]");
        }
    }
}
