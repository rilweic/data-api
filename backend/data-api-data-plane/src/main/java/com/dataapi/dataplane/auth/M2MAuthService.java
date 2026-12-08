package com.dataapi.dataplane.auth;

import com.dataapi.common.auth.HmacAuthUtil;
import com.dataapi.common.auth.JwtCredentialTokenService;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.datasource.model.DatasourceModels.GuardrailConfig;
import com.dataapi.domain.entity.AppCredential;
import com.dataapi.domain.entity.ConsumerApp;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.domain.sync.RuntimeSnapshot;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Authenticates M2M Consumer App requests via either:
 * 1) Bearer JWT (stateless verify + real-time AppCredential credId revocation check against local snapshot)
 * 2) HMAC-SHA256 signature (with full clock-ahead ~605s Nonce expiry via Redis SET ... NX EXAT
 *    and matching per-entry Caffeine Expiry fallback, or 503 if strictReplayCheck=true).
 * Then enforces version-scoped Subscription authorization strictly matching (appId, apiVersionId).
 */
@Slf4j
@Service
public class M2MAuthService {

    private final AesGcmCryptoService cryptoService;
    private final JwtCredentialTokenService jwtService;
    private final StringRedisTemplate redisTemplate;
    private final AtomicBoolean simulatedRedisOutage = new AtomicBoolean(false);

    /** Local fallback Nonce cache with exact per-entry expiration matching requestTimestamp + 305s */
    private final Cache<String, Long> localNonceCache = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfter(new Expiry<String, Long>() {
                @Override
                public long expireAfterCreate(String key, Long expireAtEpochSec, long currentTime) {
                    long remainSec = Math.max(1L, expireAtEpochSec - Instant.now().getEpochSecond());
                    return TimeUnit.SECONDS.toNanos(remainSec);
                }

                @Override
                public long expireAfterUpdate(String key, Long value, long currentTime, long currentDuration) {
                    return currentDuration;
                }

                @Override
                public long expireAfterRead(String key, Long value, long currentTime, long currentDuration) {
                    return currentDuration;
                }
            })
            .build();

    @Data
    @Builder
    @AllArgsConstructor
    public static class AuthContext {
        private Long appId;
        private Long credId;
        private String appKey;
        private Subscription subscription;
    }

    public M2MAuthService(AesGcmCryptoService cryptoService,
                          JwtCredentialTokenService jwtService,
                          StringRedisTemplate redisTemplate) {
        this.cryptoService = cryptoService;
        this.jwtService = jwtService;
        this.redisTemplate = redisTemplate;
    }

    public void setSimulatedRedisOutage(boolean down) {
        simulatedRedisOutage.set(down);
    }

    public AuthContext authenticateAndAuthorize(RuntimeSnapshot snapshot,
                                                Long apiVersionId,
                                                GuardrailConfig guardrails,
                                                HttpServletRequest request,
                                                Map<String, String> queryParams,
                                                byte[] bodyBytes) {
        String authHeader = request.getHeader("Authorization");
        String appKeyHeader = request.getHeader("X-App-Key");

        Long appId;
        Long credId;
        String appKey;

        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring("Bearer ".length()).trim();
            JwtCredentialTokenService.VerifiedToken verified;
            try {
                verified = jwtService.verify(token);
            } catch (Exception e) {
                throw new BusinessException(ErrorCode.AUTH_TOKEN_EXPIRED, "Invalid or expired Bearer JWT");
            }
            // Real-time check on BOTH ConsumerApp AND the exact AppCredential (credId) that minted this JWT (ADR-0008)
            AppCredential cred = snapshot.getCredentialsById().get(verified.getCredId());
            verifyCredentialActive(cred);
            ConsumerApp app = snapshot.getConsumerAppsById().get(verified.getAppId());
            verifyAppActive(app);
            if (cred.getAppId() == null || !cred.getAppId().equals(app.getId())) {
                throw new BusinessException(ErrorCode.AUTH_TOKEN_INVALID,
                        "JWT appId does not match the credential owner");
            }
            appId = app.getId();
            credId = cred.getId();
            appKey = cred.getAppKey();
        } else if (appKeyHeader != null && !appKeyHeader.isBlank()) {
            String tsHeader = request.getHeader("X-Timestamp");
            String nonce = request.getHeader("X-Nonce");
            String signature = request.getHeader("X-Signature");
            if (tsHeader == null || nonce == null || nonce.isBlank() || signature == null) {
                throw new BusinessException(ErrorCode.AUTH_SIGNATURE_INVALID,
                        "Missing HMAC headers (X-App-Key, X-Timestamp, X-Nonce, X-Signature)");
            }
            long requestTs;
            try {
                requestTs = Long.parseLong(tsHeader.trim());
            } catch (NumberFormatException e) {
                throw new BusinessException(ErrorCode.AUTH_SIGNATURE_INVALID, "Invalid X-Timestamp");
            }
            long serverNow = Instant.now().getEpochSecond();
            if (!HmacAuthUtil.isTimestampWithinWindow(requestTs, serverNow)) {
                throw new BusinessException(ErrorCode.AUTH_SIGNATURE_INVALID, "Request timestamp outside ±300s window");
            }

            AppCredential cred = snapshot.getCredentialsByAppKey().get(appKeyHeader.trim());
            verifyCredentialActive(cred);
            ConsumerApp app = snapshot.getConsumerAppsById().get(cred.getAppId());
            verifyAppActive(app);

            String secret = cryptoService.decrypt(cred.getAppSecretCiphertext());
            String canonical = HmacAuthUtil.canonicalPayload(
                    request.getMethod(), request.getRequestURI(), queryParams, bodyBytes, requestTs, nonce);
            if (!HmacAuthUtil.verify(secret, canonical, signature)) {
                throw new BusinessException(ErrorCode.AUTH_SIGNATURE_INVALID, "HMAC-SHA256 signature mismatch");
            }

            // Full-window Nonce anti-replay (requestTimestamp + 305s) using atomic SET ... NX EXAT
            long expireAtEpochSec = HmacAuthUtil.computeNonceExpireAtEpochSec(requestTs);
            enforceNonceNotReplayed(cred.getAppKey(), nonce, expireAtEpochSec,
                    Boolean.TRUE.equals(guardrails.getStrictReplayCheck()));

            appId = app.getId();
            credId = cred.getId();
            appKey = cred.getAppKey();
        } else {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED,
                    "M2M authentication required (Authorization: Bearer <jwt> or HMAC X-App-Key headers)");
        }

        // Version-scoped Subscription authorization: strictly bound to (appId, apiVersionId)
        Subscription sub = snapshot.getSubscriptionsByAppAndVersion()
                .get(RuntimeSnapshot.subscriptionKey(appId, apiVersionId));
        if (sub == null || !"APPROVED".equalsIgnoreCase(sub.getStatus())
                || (sub.getExpiresAt() != null && sub.getExpiresAt().isBefore(LocalDateTime.now()))) {
            throw new BusinessException(ErrorCode.SUBSCRIPTION_VERSION_NOT_GRANTED,
                    "ConsumerApp " + appKey + " is not subscribed to API version id=" + apiVersionId);
        }

        return AuthContext.builder()
                .appId(appId)
                .credId(credId)
                .appKey(appKey)
                .subscription(sub)
                .build();
    }

    private void enforceNonceNotReplayed(String appKey, String nonce, long expireAtEpochSec, boolean strictReplayCheck) {
        String key = "nonce:" + appKey + ":" + nonce;
        if (!simulatedRedisOutage.get()) {
            try {
                Boolean acquired = redisTemplate.execute((RedisCallback<Boolean>) conn -> conn.stringCommands().set(
                        key.getBytes(StandardCharsets.UTF_8),
                        "1".getBytes(StandardCharsets.UTF_8),
                        Expiration.unixTimestamp(expireAtEpochSec, TimeUnit.SECONDS),
                        RedisStringCommands.SetOption.SET_IF_ABSENT));
                if (!Boolean.TRUE.equals(acquired)) {
                    throw new BusinessException(ErrorCode.AUTH_REPLAY_DETECTED, "Duplicate HMAC nonce detected");
                }
                return;
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                log.warn("Redis unavailable during HMAC nonce dedup for appKey={}", appKey);
            }
        }

        if (strictReplayCheck) {
            throw new BusinessException(ErrorCode.REDIS_STRICT_GUARD_UNAVAILABLE,
                    "Strict HMAC replay guard unavailable while Redis is unreachable");
        }
        // Local Caffeine fallback with identical requestTimestamp + 305s expiration
        Long existing = localNonceCache.asMap().putIfAbsent(key, expireAtEpochSec);
        if (existing != null) {
            throw new BusinessException(ErrorCode.AUTH_REPLAY_DETECTED, "Duplicate HMAC nonce detected (local fallback)");
        }
    }

    private void verifyCredentialActive(AppCredential cred) {
        if (cred == null || "REVOKED".equalsIgnoreCase(cred.getStatus())
                || (cred.getExpiresAt() != null && cred.getExpiresAt().isBefore(LocalDateTime.now()))) {
            throw new BusinessException(ErrorCode.AUTH_CREDENTIAL_REVOKED, "App credential is revoked or expired");
        }
    }

    private void verifyAppActive(ConsumerApp app) {
        if (app == null || !"ACTIVE".equalsIgnoreCase(app.getStatus())) {
            throw new BusinessException(ErrorCode.APP_SUSPENDED, "Consumer app is suspended or disabled");
        }
    }
}
