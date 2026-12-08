package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.domain.entity.AppCredential;
import com.dataapi.domain.entity.ConsumerApp;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.domain.mapper.AppCredentialMapper;
import com.dataapi.domain.mapper.ConsumerAppMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.SubscriptionMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Manages M2M Consumer Apps and App Credentials with zero-downtime key rotation (max 2 active credentials)
 * and transactional revocation broadcast (ADR-0008).
 */
@Service
@RequiredArgsConstructor
public class ConsumerAppService {

    private final ConsumerAppMapper consumerAppMapper;
    private final AppCredentialMapper credentialMapper;
    private final DataApiMapper dataApiMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final AesGcmCryptoService cryptoService;
    private final TransactionalSyncPublisher syncPublisher;
    private final SecureRandom secureRandom = new SecureRandom();

    @Value("${data-api.security.aes-key-version:v1}")
    private String aesKeyVersion;

    @Data
    @Builder
    public static class IssuedCredentialView {
        private Long credentialId;
        private Long appId;
        private String appKey;
        /** Returned in plaintext ONLY once upon issuance; never displayed again */
        private String appSecretOnce;
        private String status;
    }

    public List<ConsumerApp> listApps() {
        return consumerAppMapper.selectList(new LambdaQueryWrapper<ConsumerApp>().orderByDesc(ConsumerApp::getId));
    }

    public List<ConsumerApp> listAppsForWorkspaces(Set<Long> allowedWorkspaceIds) {
        if (allowedWorkspaceIds == null) return listApps();
        if (allowedWorkspaceIds.isEmpty()) return List.of();
        List<Long> apiIds = dataApiMapper.selectList(new LambdaQueryWrapper<DataApi>()
                        .in(DataApi::getWorkspaceId, allowedWorkspaceIds))
                .stream().map(DataApi::getId).toList();
        if (apiIds.isEmpty()) return List.of();
        List<Long> appIds = subscriptionMapper.selectList(new LambdaQueryWrapper<Subscription>()
                        .in(Subscription::getApiId, apiIds))
                .stream().map(Subscription::getAppId).distinct().toList();
        if (appIds.isEmpty()) return List.of();
        return consumerAppMapper.selectList(new LambdaQueryWrapper<ConsumerApp>()
                .in(ConsumerApp::getId, appIds)
                .orderByDesc(ConsumerApp::getId));
    }

    public List<ConsumerApp> listAppsByOwner(Long ownerUserId) {
        return consumerAppMapper.selectList(new LambdaQueryWrapper<ConsumerApp>()
                .eq(ConsumerApp::getOwnerUserId, ownerUserId)
                .orderByDesc(ConsumerApp::getId));
    }

    public List<AppCredential> listCredentials(Long appId) {
        List<AppCredential> list = credentialMapper.selectList(
                new LambdaQueryWrapper<AppCredential>().eq(AppCredential::getAppId, appId).orderByDesc(AppCredential::getId));
        list.forEach(c -> c.setAppSecretCiphertext(null));
        return list;
    }

    @Transactional(rollbackFor = Exception.class)
    public ConsumerApp createApp(String appCode, String name, String description,
                                 Long ownerUserId, String department, Long operatorId) {
        ConsumerApp app = new ConsumerApp();
        app.setAppCode(appCode);
        app.setName(name);
        app.setDescription(description);
        app.setOwnerUserId(ownerUserId);
        app.setDepartment(department);
        app.setStatus("ACTIVE");
        app.setCreatedBy(operatorId);
        consumerAppMapper.insert(app);

        syncPublisher.recordAndSchedulePublish("CONSUMER_APP", app.getId(), "UPSERT");
        return app;
    }

    @Transactional(rollbackFor = Exception.class)
    public IssuedCredentialView issueCredential(Long appId, Long operatorId) {
        ConsumerApp app = consumerAppMapper.selectById(appId);
        if (app == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Consumer App not found: " + appId);
        }
        long activeCount = credentialMapper.selectCount(new LambdaQueryWrapper<AppCredential>()
                .eq(AppCredential::getAppId, appId)
                .in(AppCredential::getStatus, List.of("ACTIVE", "ROTATING")));
        if (activeCount >= 2) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "At most 2 active/rotating credentials are permitted per Consumer App; revoke an old key first");
        }

        String appKey = "ak_" + randomHex(12);
        String rawSecret = "sk_" + randomHex(24);

        AppCredential cred = new AppCredential();
        cred.setAppId(appId);
        cred.setAppKey(appKey);
        cred.setAppSecretCiphertext(cryptoService.encrypt(rawSecret));
        cred.setSecretKeyVersion(aesKeyVersion);
        cred.setStatus("ACTIVE");
        cred.setCreatedBy(operatorId);
        credentialMapper.insert(cred);

        syncPublisher.recordAndSchedulePublish("CREDENTIAL", cred.getId(), "UPSERT");
        return IssuedCredentialView.builder()
                .credentialId(cred.getId())
                .appId(appId)
                .appKey(appKey)
                .appSecretOnce(rawSecret)
                .status(cred.getStatus())
                .build();
    }

    @Transactional(rollbackFor = Exception.class)
    public void revokeCredential(Long credId) {
        AppCredential cred = credentialMapper.selectById(credId);
        if (cred == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "App Credential not found: " + credId);
        }
        cred.setStatus("REVOKED");
        credentialMapper.updateById(cred);
        syncPublisher.recordAndSchedulePublish("CREDENTIAL", cred.getId(), "REVOKE");
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateAppStatus(Long appId, String status) {
        ConsumerApp app = consumerAppMapper.selectById(appId);
        if (app == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Consumer App not found: " + appId);
        }
        app.setStatus(status);
        consumerAppMapper.updateById(app);
        syncPublisher.recordAndSchedulePublish("CONSUMER_APP", app.getId(), "UPSERT");
    }

    private String randomHex(int numBytes) {
        byte[] bytes = new byte[numBytes];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
