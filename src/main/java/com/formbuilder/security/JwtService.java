package com.formbuilder.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Issues and verifies HS256 JWTs carrying <code>{ id, role }</code> with a one day lifetime.
 * The secret comes from <code>JWT_SECRET</code>; there is no hard-coded fallback: when it is not
 * configured an ephemeral random secret is generated (tokens then do not survive a restart).
 */
@Component
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    public static final Duration TOKEN_TTL = Duration.ofDays(1);

    private final SecretKey key;

    public JwtService(@Value("${app.jwt.secret:}") String secret) {
        byte[] bytes;
        if (secret == null || secret.isBlank()) {
            log.warn("JWT_SECRET is not set: using a random ephemeral secret; issued tokens will be invalid after restart");
            bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
        } else {
            bytes = secret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 32) {
                // HS256 needs at least 256 bits of key material.
                bytes = sha256(bytes);
            }
        }
        this.key = Keys.hmacShaKeyFor(bytes);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String generateToken(Long id, String role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .claim("id", id)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(TOKEN_TTL)))
                .signWith(key)
                .compact();
    }

    /** Verifies signature and expiry; empty when the token is not valid. */
    public Optional<Claims> parseClaims(String token) {
        try {
            return Optional.of(Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload());
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public Optional<CurrentUser> authenticate(String token) {
        return parseClaims(token).flatMap(claims -> {
            Object rawId = claims.get("id");
            Long id;
            try {
                if (rawId instanceof Number n) {
                    id = n.longValue();
                } else if (rawId instanceof String s) {
                    id = Long.parseLong(s.trim());
                } else {
                    return Optional.empty();
                }
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
            Object role = claims.get("role");
            return Optional.of(new CurrentUser(id, role == null ? null : role.toString()));
        });
    }
}
