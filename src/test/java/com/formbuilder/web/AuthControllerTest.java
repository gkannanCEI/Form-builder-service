package com.formbuilder.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.grants.entity.GrantsUser;
import com.formbuilder.grants.repo.GrantsUserRepository;
import com.formbuilder.security.JwtService;
import io.jsonwebtoken.Claims;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import jakarta.persistence.EntityManagerFactory;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private GrantsUserRepository users;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @BeforeEach
    void createGrantsSchema() {
        com.formbuilder.GrantsTestSchema.ensure(grantsEmf);
    }

    private String json(Map<String, ?> body) throws Exception {
        return objectMapper.writeValueAsString(body);
    }

    private static String unique() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void registerThenLoginReturnsValidJwt() throws Exception {
        String n = unique();
        String email = n + "@example.com";

        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "u-" + n, "email", email, "password", "secret123"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message").value("User registered successfully"))
                .andExpect(jsonPath("$.userId").isNumber());

        GrantsUser stored = users.findByEmail(email).orElseThrow();
        assertThat(stored.getPassword()).isEqualTo(stored.getPasswordHash());
        assertThat(passwordEncoder.matches("secret123", stored.getPasswordHash())).isTrue();
        assertThat(stored.getRole()).isEqualTo("user");
        assertThat(stored.getActive()).isTrue();
        assertThat(stored.getVersion()).isEqualTo(1L);
        assertThat(stored.getCreatedUser()).isEqualTo("u-" + n);

        String response = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", email, "password", "secret123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString())
                .andExpect(jsonPath("$.user.username").value("u-" + n))
                .andExpect(jsonPath("$.user.email").value(email))
                .andExpect(jsonPath("$.user.role").value("user"))
                .andReturn().getResponse().getContentAsString();

        JsonNode root = objectMapper.readTree(response);
        String token = root.get("token").asText();
        Claims claims = jwtService.parseClaims(token).orElseThrow();
        assertThat(((Number) claims.get("id")).longValue()).isEqualTo(stored.getId());
        assertThat(claims.get("role")).isEqualTo("user");
        long lifetimeSeconds = (claims.getExpiration().getTime() - claims.getIssuedAt().getTime()) / 1000;
        assertThat(lifetimeSeconds).isBetween(86399L, 86401L);
    }

    @Test
    void loginWithWrongPasswordIsUnauthorized() throws Exception {
        String n = unique();
        String email = n + "@example.com";
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "u-" + n, "email", email, "password", "secret123"))))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", email, "password", "wrong"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid credentials"));
    }

    @Test
    void registerValidatesInputAndDuplicates() throws Exception {
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "x", "email", "x@example.com"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Username, email, and password are required"));

        String n = unique();
        String email = n + "@example.com";
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "u-" + n, "email", email, "password", "pw", "role", "admin"))))
                .andExpect(status().isCreated());
        assertThat(users.findByEmail(email).orElseThrow().getRole()).isEqualTo("admin");

        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "other-" + n, "email", email, "password", "pw"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Email already exists"));

        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "u-" + n, "email", "new-" + email, "password", "pw"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Username already exists"));
    }

    @Test
    void loginValidationUnknownUserAndDeactivatedAccount() throws Exception {
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", "a@example.com"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Email and password are required"));

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", "nobody-" + unique() + "@example.com", "password", "pw"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("User not found"));

        String n = unique();
        String email = n + "@example.com";
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", "u-" + n, "email", email, "password", "pw"))))
                .andExpect(status().isCreated());
        GrantsUser user = users.findByEmail(email).orElseThrow();
        user.setActive(false);
        users.save(user);
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", email, "password", "pw"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("This account has been deactivated"));
    }

    @Test
    void loginFallsBackToLegacyPasswordColumn() throws Exception {
        String n = unique();
        GrantsUser legacy = new GrantsUser();
        legacy.setUsername("legacy-" + n);
        legacy.setEmail(n + "@example.com");
        legacy.setPassword(passwordEncoder.encode("legacy-pw"));
        users.save(legacy);

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("email", n + "@example.com", "password", "legacy-pw"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString());
    }

    @Test
    void protectedEndpointRequiresValidToken() throws Exception {
        mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Access denied. No token provided."));

        mockMvc.perform(post("/api/access-codes").contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid token."));
    }

    @Test
    void anonymousRequestsToPublicEndpointsAreAccepted() throws Exception {
        mockMvc.perform(get("/")).andExpect(status().isOk());
        // An invalid token on an optional-auth/public endpoint is ignored.
        mockMvc.perform(get("/").header("Authorization", "Bearer garbage")).andExpect(status().isOk());
        mockMvc.perform(get("/api/access-codes/NOPE").header("Authorization", "Bearer garbage"))
                .andExpect(status().isNotFound());
    }
}
