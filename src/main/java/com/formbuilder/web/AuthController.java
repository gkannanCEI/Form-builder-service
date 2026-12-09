package com.formbuilder.web;

import com.formbuilder.grants.entity.GrantsUser;
import com.formbuilder.grants.repo.GrantsUserRepository;
import com.formbuilder.security.JwtService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Registration and login against the shared <code>grants-dpp</code> users table. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final GrantsUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthController(GrantsUserRepository users, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    /** POST /api/auth/register. Both password and password_hash receive the same bcrypt hash. */
    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody(required = false) Map<String, Object> body) {
        try {
            String username = text(body, "username");
            String email = text(body, "email");
            String password = text(body, "password");
            String role = text(body, "role");

            if (username == null || email == null || password == null) {
                return message(HttpStatus.BAD_REQUEST, "Username, email, and password are required");
            }

            Optional<GrantsUser> existing = users.findFirstByUsernameOrEmail(username, email);
            if (existing.isPresent()) {
                String field = email.equals(existing.get().getEmail()) ? "Email" : "Username";
                return message(HttpStatus.BAD_REQUEST, field + " already exists");
            }

            String hash = passwordEncoder.encode(password);
            Instant now = Instant.now();
            GrantsUser user = new GrantsUser();
            user.setUsername(username);
            user.setEmail(email);
            user.setPassword(hash);
            user.setPasswordHash(hash);
            user.setRole(role != null ? role : "user");
            user.setActive(true);
            user.setCreatedUser(username);
            user.setUpdatedUser(username);
            user.setCreatedDate(now);
            user.setUpdatedDate(now);
            user.setVersion(1L);
            user = users.save(user);

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("message", "User registered successfully");
            res.put("userId", user.getId());
            return ResponseEntity.status(HttpStatus.CREATED).body(res);
        } catch (Exception e) {
            log.error("Registration error", e);
            return error(e);
        }
    }

    /** POST /api/auth/login. Checks password_hash first, falling back to password. */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) Map<String, Object> body) {
        try {
            String email = text(body, "email");
            String password = text(body, "password");
            if (email == null || password == null) {
                return message(HttpStatus.BAD_REQUEST, "Email and password are required");
            }

            Optional<GrantsUser> found = users.findByEmail(email);
            if (found.isEmpty()) {
                return message(HttpStatus.NOT_FOUND, "User not found");
            }
            GrantsUser user = found.get();

            if (Boolean.FALSE.equals(user.getActive())) {
                return message(HttpStatus.FORBIDDEN, "This account has been deactivated");
            }

            String storedHash = notEmpty(user.getPasswordHash()) ? user.getPasswordHash() : user.getPassword();
            if (!notEmpty(storedHash)) {
                log.error("User {} has no password or password_hash set", user.getId());
                return message(HttpStatus.UNAUTHORIZED, "Invalid credentials");
            }

            if (!passwordEncoder.matches(password, storedHash)) {
                return message(HttpStatus.UNAUTHORIZED, "Invalid credentials");
            }

            String token = jwtService.generateToken(user.getId(), user.getRole());

            Map<String, Object> userJson = new LinkedHashMap<>();
            userJson.put("id", user.getId());
            userJson.put("username", user.getUsername());
            userJson.put("email", user.getEmail());
            userJson.put("role", user.getRole());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("token", token);
            res.put("user", userJson);
            return ResponseEntity.ok(res);
        } catch (Exception e) {
            log.error("Login error", e);
            return error(e);
        }
    }

    private static boolean notEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    /** Returns the property as a string, or null when absent/empty (JavaScript falsy check). */
    private static String text(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object v = body.get(key);
        if (v == null) {
            return null;
        }
        String s = v.toString();
        return s.isEmpty() ? null : s;
    }

    private static ResponseEntity<Map<String, Object>> message(HttpStatus status, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        return ResponseEntity.status(status).body(res);
    }

    private static ResponseEntity<Map<String, Object>> error(Exception e) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(res);
    }
}
