package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.forms.entity.AccessCode;
import com.formbuilder.forms.repo.AccessCodeRepository;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.security.JwtService;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccessCodeControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private FormRepository forms;
    @Autowired
    private AccessCodeRepository accessCodes;
    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @BeforeEach
    void createGrantsSchema() {
        com.formbuilder.GrantsTestSchema.ensure(grantsEmf);
    }

    private String bearer(long userId) {
        return "Bearer " + jwtService.generateToken(userId, "user");
    }

    private Form createForm(long creatorId) {
        Form form = new Form();
        form.setTitle("Access form");
        form.setCreatorId(creatorId);

        Section second = new Section();
        second.setTitle("Second");
        second.setSortOrder(1);
        form.addSection(second);

        Section first = new Section();
        first.setTitle("First");
        first.setSortOrder(0);
        form.addSection(first);

        Field f2 = new Field();
        f2.setLabel("Email");
        f2.setType("text");
        f2.setSortOrder(1);
        first.addField(f2);
        Field f1 = new Field();
        f1.setLabel("Name");
        f1.setType("text");
        f1.setSortOrder(0);
        first.addField(f1);

        return forms.save(form);
    }

    @Test
    void ownerGeneratesAccessCodeAndAnyoneCanValidateIt() throws Exception {
        long userId = 1001L;
        Form form = createForm(userId);
        String expiresAt = Instant.now().plusSeconds(3600).toString();

        String body = objectMapper.writeValueAsString(Map.of("formId", form.getId().toString(), "expiresAt", expiresAt));
        String response = mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON)
                        .content(body).header("Authorization", bearer(userId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.matchesPattern("[0-9A-F]{8}")))
                .andExpect(jsonPath("$.formId").value(form.getId().toString()))
                .andExpect(jsonPath("$.used").value(false))
                .andReturn().getResponse().getContentAsString();
        String code = objectMapper.readTree(response).get("code").asText();
        assertThat(accessCodes.findByCode(code)).isPresent();

        // public validation, no token
        mockMvc.perform(get("/api/access-codes/" + code))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.form.id").value(form.getId().toString()))
                .andExpect(jsonPath("$.form.title").value("Access form"))
                .andExpect(jsonPath("$.form.Sections.length()").value(2))
                .andExpect(jsonPath("$.form.Sections[0].title").value("First"))
                .andExpect(jsonPath("$.form.Sections[1].title").value("Second"))
                .andExpect(jsonPath("$.form.Sections[0].Fields[0].label").value("Name"))
                .andExpect(jsonPath("$.form.Sections[0].Fields[1].label").value("Email"));
    }

    @Test
    void generateRequiresOwnershipAndExistingForm() throws Exception {
        Form form = createForm(2002L);

        mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("formId", form.getId().toString())))
                        .header("Authorization", bearer(3003L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Unauthorized"));

        mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("formId", UUID.randomUUID().toString())))
                        .header("Authorization", bearer(2002L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Form not found"));

        mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("formId", form.getId().toString()))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validateHandlesUnknownExpiredAndOrphanedCodes() throws Exception {
        mockMvc.perform(get("/api/access-codes/DOESNOTEXIST"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Invalid access code"));

        AccessCode expired = new AccessCode();
        expired.setCode("EXP-" + UUID.randomUUID());
        expired.setFormId(UUID.randomUUID());
        expired.setExpiresAt(Instant.now().minusSeconds(60));
        accessCodes.save(expired);
        mockMvc.perform(get("/api/access-codes/" + expired.getCode()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Access code expired"));

        AccessCode orphan = new AccessCode();
        orphan.setCode("ORPH-" + UUID.randomUUID());
        orphan.setFormId(UUID.randomUUID());
        accessCodes.save(orphan);
        mockMvc.perform(get("/api/access-codes/" + orphan.getCode()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Form associated with this access code no longer exists"));
    }
}
