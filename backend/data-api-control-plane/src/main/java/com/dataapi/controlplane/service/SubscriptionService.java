package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.ConsumerApp;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.ConsumerAppMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.SubscriptionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Manages version-scoped Subscriptions bound strictly to (app_id, api_version_id).
 * Never implicitly grants access to future API Versions.
 */
@Service
@RequiredArgsConstructor
public class SubscriptionService {

    private final SubscriptionMapper subscriptionMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final TransactionalSyncPublisher syncPublisher;

    public List<Subscription> listAll(String status) {
        LambdaQueryWrapper<Subscription> qw = new LambdaQueryWrapper<Subscription>().orderByDesc(Subscription::getId);
        if (status != null && !status.isBlank()) {
            qw.eq(Subscription::getStatus, status);
        }
        return subscriptionMapper.selectList(qw);
    }

    public List<Subscription> listByApp(Long appId) {
        return subscriptionMapper.selectList(new LambdaQueryWrapper<Subscription>()
                .eq(Subscription::getAppId, appId)
                .orderByDesc(Subscription::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription apply(Long appId, Long apiVersionId, String applyReason,
                              Integer requestedQps, Long requestedDailyQuota, Long operatorId) {
        ConsumerApp app = consumerAppMapper.selectById(appId);
        if (app == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Consumer App not found: " + appId);
        }
        ApiVersion ver = apiVersionMapper.selectById(apiVersionId);
        if (ver == null || !"PUBLISHED".equals(ver.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Only PUBLISHED API Versions can be subscribed");
        }
        DataApi api = dataApiMapper.selectById(ver.getApiId());

        Subscription sub = new Subscription();
        sub.setAppId(appId);
        sub.setApiId(ver.getApiId());
        sub.setApiVersionId(ver.getId());
        sub.setVersionTag(ver.getVersionTag());
        sub.setApplyReason(applyReason);
        sub.setRequestedQps(requestedQps);
        sub.setRequestedDailyQuota(requestedDailyQuota);
        sub.setQuotaMode("SOFT");
        sub.setCreatedBy(operatorId);

        if (api != null && "OPEN".equalsIgnoreCase(api.getAccessLevel())) {
            sub.setStatus("APPROVED");
            sub.setApprovedQps(requestedQps != null ? Math.min(requestedQps, 20) : 10);
            sub.setApprovedDailyQuota(requestedDailyQuota != null ? Math.min(requestedDailyQuota, 10000L) : 5000L);
            sub.setApprovedAt(LocalDateTime.now());
            sub.setApprovalComment("Auto-approved (OPEN access level)");
        } else {
            sub.setStatus("PENDING");
        }

        subscriptionMapper.insert(sub);
        if ("APPROVED".equals(sub.getStatus())) {
            syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "UPSERT");
        }
        return sub;
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription approve(Long subscriptionId,
                                Integer approvedQps,
                                Long approvedDailyQuota,
                                Long approvedMonthlyQuota,
                                String quotaMode,
                                String comment,
                                Long approverId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + subscriptionId);
        }
        String mode = (quotaMode != null && "HARD".equalsIgnoreCase(quotaMode)) ? "HARD" : "SOFT";
        sub.setStatus("APPROVED");
        sub.setQuotaMode(mode);
        sub.setApprovedQps(approvedQps);
        sub.setApprovedDailyQuota(approvedDailyQuota);
        sub.setApprovedMonthlyQuota(approvedMonthlyQuota);
        sub.setApproverId(approverId);
        sub.setApprovalComment(comment);
        sub.setApprovedAt(LocalDateTime.now());
        subscriptionMapper.updateById(sub);

        syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "UPSERT");
        return sub;
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription revoke(Long subscriptionId, String comment, Long operatorId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + subscriptionId);
        }
        sub.setStatus("REVOKED");
        sub.setApproverId(operatorId);
        sub.setApprovalComment(comment);
        subscriptionMapper.updateById(sub);

        syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "REVOKE");
        return sub;
    }
}
