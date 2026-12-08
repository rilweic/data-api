package com.dataapi.dataplane.web;

import com.dataapi.common.auth.JwtCredentialTokenService;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.dataplane.sync.ContiguousWatermarkSyncManager;
import com.dataapi.domain.entity.AppCredential;
import com.dataapi.domain.entity.ConsumerApp;
import com.dataapi.domain.sync.RuntimeSnapshot;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * OAuth2 Client Credentials endpoint issuing short-lived Bearer JWTs containing credId (ADR-0008).
 */
@RestController
@RequiredArgsConstructor
public class OAuthTokenController {

    private final ContiguousWatermarkSyncManager syncManager;
    private final AesGcmCryptoService cryptoService;
    private final JwtCredentialTokenService jwtService;

    @Data
    public static class TokenRequest {
        private String grantType;
        private String clientId;
        private String clientSecret;
    }

    @PostMapping("/oauth/token")
    public ResponseEntity<ApiResponse<?>> issueToken(@RequestBody TokenRequest req) {
        String requestId = "tok_" + UUID.randomUUID().toString().replace("-", "");
        try {
            if (!syncManager.isLeaseHealthy()) {
                throw new BusinessException(ErrorCode.SNAPSHOT_LEASE_EXPIRED);
            }
            if (req.getClientId() == null || req.getClientSecret() == null) {
                throw new BusinessException(ErrorCode.AUTH_REQUIRED, "clientId and clientSecret are required");
            }
            RuntimeSnapshot snapshot = syncManager.currentSnapshot();
            AppCredential cred = snapshot.getCredentialsByAppKey().get(req.getClientId());
            if (cred == null || "REVOKED".equalsIgnoreCase(cred.getStatus())
                    || (cred.getExpiresAt() != null && cred.getExpiresAt().isBefore(LocalDateTime.now()))) {
                throw new BusinessException(ErrorCode.AUTH_CREDENTIAL_REVOKED, "Invalid or revoked client credentials");
            }
            ConsumerApp app = snapshot.getConsumerAppsById().get(cred.getAppId());
            if (app == null || !"ACTIVE".equalsIgnoreCase(app.getStatus())) {
                throw new BusinessException(ErrorCode.APP_SUSPENDED, "Consumer app is suspended or missing");
            }
            String storedSecret = cryptoService.decrypt(cred.getAppSecretCiphertext());
            if (!MessageDigest.isEqual(
                    storedSecret.getBytes(StandardCharsets.UTF_8),
                    req.getClientSecret().getBytes(StandardCharsets.UTF_8))) {
                throw new BusinessException(ErrorCode.AUTH_SIGNATURE_INVALID, "Invalid client secret");
            }

            String jwt = jwtService.issueToken(app.getId(), cred.getId(), cred.getAppKey());
            return ResponseEntity.ok(ApiResponse.ok(requestId, Map.of(
                    "access_token", jwt,
                    "token_type", "Bearer",
                    "expires_in", 1800
            )));
        } catch (BusinessException ex) {
            return ResponseEntity.status(ex.getErrorCode().getHttpStatus())
                    .body(ApiResponse.fail(requestId, ex.getErrorCode(), ex.getMessage()));
        }
    }
}
