package com.dataapi.common.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.Builder;
import lombok.Data;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * Issues and verifies short-lived M2M Bearer JWTs embedding credId for real-time revocation checks (ADR-0008).
 */
public class JwtCredentialTokenService {

    private static final String CLAIM_APP_ID = "appId";
    private static final String CLAIM_CRED_ID = "credId";
    private static final String CLAIM_APP_KEY = "appKey";

    private final SecretKey signingKey;
    private final long defaultTtlSeconds;

    public JwtCredentialTokenService(String secret, long defaultTtlSeconds) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("JWT signing secret must be at least 32 bytes");
        }
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.defaultTtlSeconds = defaultTtlSeconds;
    }

    @Data
    @Builder
    public static class VerifiedToken {
        private Long appId;
        private Long credId;
        private String appKey;
        private String jti;
        private Instant expiresAt;
    }

    public String issueToken(Long appId, Long credId, String appKey) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(defaultTtlSeconds);
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(appKey)
                .claim(CLAIM_APP_ID, appId)
                .claim(CLAIM_CRED_ID, credId)
                .claim(CLAIM_APP_KEY, appKey)
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .signWith(signingKey)
                .compact();
    }

    public VerifiedToken verify(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        return VerifiedToken.builder()
                .appId(claims.get(CLAIM_APP_ID, Number.class).longValue())
                .credId(claims.get(CLAIM_CRED_ID, Number.class).longValue())
                .appKey(claims.get(CLAIM_APP_KEY, String.class))
                .jti(claims.getId())
                .expiresAt(claims.getExpiration().toInstant())
                .build();
    }
}
