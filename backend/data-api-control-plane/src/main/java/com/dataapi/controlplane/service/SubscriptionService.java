package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import java.util.Set;

/**
 * Manages version-scoped Subscriptions bound strictly to (app_id, api_version_id).
 * Strictly validates positive lower bounds (> 0) for QPS and Quotas; "unlimited" requires explicit admin opt-in.
 */
@Service
@RequiredArgsConstructor
public class SubscriptionService {

    private static final int OPEN_DEFAULT_QPS = 10;
    private static final int OPEN_MAX_QPS = 20;
    private static final long OPEN_DEFAULT_DAILY_QUOTA = 5000L;
    private static final long OPEN_MAX_DAILY_QUOTA = 10000L;
    private static final long OPEN_DEFAULT_MONTHLY_QUOTA = 100000L;

    private final SubscriptionMapper subscriptionMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final TransactionalSyncPublisher syncPublisher;

    public List<Subscription> listAll(String status) {
        return listForWorkspaces(null, status);
    }

    public List<Subscription> listForWorkspaces(Set<Long> allowedWorkspaceIds, String status) {
        LambdaQueryWrapper<Subscription> qw = new LambdaQueryWrapper<Subscription>().orderByDesc(Subscription::getId);
        if (allowedWorkspaceIds != null) {
            if (allowedWorkspaceIds.isEmpty()) {
                return List.of();
            }
            List<Long> apiIds = dataApiMapper.selectList(
                            new LambdaQueryWrapper<DataApi>().in(DataApi::getWorkspaceId, allowedWorkspaceIds))
                    .stream().map(DataApi::getId).toList();
            if (apiIds.isEmpty()) {
                return List.of();
            }
            qw.in(Subscription::getApiId, apiIds);
        }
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
        if (requestedQps != null && requestedQps <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "requestedQps must be > 0");
        }
        if (requestedDailyQuota != null && requestedDailyQuota <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "requestedDailyQuota must be > 0");
        }
        ConsumerApp app = consumerAppMapper.selectById(appId);
        if (app == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Consumer App not found: " + appId);
        }
        ApiVersion ver = apiVersionMapper.selectById(apiVersionId);
        if (ver == null || !"PUBLISHED".equals(ver.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Only PUBLISHED API Versions can be subscribed");
        }
        DataApi api = dataApiMapper.selectById(ver.getApiId());
        List<Subscription> existingList = subscriptionMapper.selectList(new LambdaQueryWrapper<Subscription>()
                .eq(Subscription::getAppId, appId)
                .eq(Subscription::getApiVersionId, apiVersionId)
                .orderByDesc(Subscription::getId));
        Subscription existing = existingList.isEmpty() ? null : existingList.get(0);
        if (existing != null && !"REVOKED".equals(existing.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "This Consumer App already has a Subscription for the selected API Version");
        }

        Subscription sub;
        if (existing != null) {
            // A REVOKED subscription may be re-applied: reset it instead of violating uk_sub_app_ver.
            sub = existing;
            sub.setApiId(ver.getApiId());
            sub.setVersionTag(ver.getVersionTag());
            sub.setApplyReason(applyReason);
            sub.setRequestedQps(requestedQps);
            sub.setRequestedDailyQuota(requestedDailyQuota);
            sub.setQuotaMode("SOFT");
            sub.setStatus("PENDING");
            sub.setApprovedQps(null);
            sub.setApprovedDailyQuota(null);
            sub.setApprovedMonthlyQuota(null);
            sub.setApproverId(null);
            sub.setApprovalComment(null);
            sub.setApprovedAt(null);
            sub.setCreatedBy(operatorId);
        } else {
            sub = new Subscription();
            sub.setAppId(appId);
            sub.setApiId(ver.getApiId());
            sub.setApiVersionId(ver.getId());
            sub.setVersionTag(ver.getVersionTag());
            sub.setApplyReason(applyReason);
            sub.setRequestedQps(requestedQps);
            sub.setRequestedDailyQuota(requestedDailyQuota);
            sub.setQuotaMode("SOFT");
            sub.setCreatedBy(operatorId);
        }

        if (api != null && "OPEN".equalsIgnoreCase(api.getAccessLevel())) {
            int boundedQps = requestedQps != null ? Math.max(1, Math.min(requestedQps, OPEN_MAX_QPS)) : OPEN_DEFAULT_QPS;
            long boundedDaily = requestedDailyQuota != null
                    ? Math.max(1L, Math.min(requestedDailyQuota, OPEN_MAX_DAILY_QUOTA))
                    : OPEN_DEFAULT_DAILY_QUOTA;
            sub.setStatus("APPROVED");
            sub.setApprovedQps(boundedQps);
            sub.setApprovedDailyQuota(boundedDaily);
            sub.setApprovedMonthlyQuota(Math.max(boundedDaily, OPEN_DEFAULT_MONTHLY_QUOTA));
            sub.setApprovedAt(LocalDateTime.now());
            sub.setApprovalComment("Auto-approved (OPEN access level)");
        }

        if (existing == null) {
            subscriptionMapper.insert(sub);
        } else {
            int updated = subscriptionMapper.update(null, new LambdaUpdateWrapper<Subscription>()
                    .eq(Subscription::getId, existing.getId())
                    .eq(Subscription::getStatus, "REVOKED")
                    .set(Subscription::getApiId, sub.getApiId())
                    .set(Subscription::getVersionTag, sub.getVersionTag())
                    .set(Subscription::getApplyReason, sub.getApplyReason())
                    .set(Subscription::getRequestedQps, sub.getRequestedQps())
                    .set(Subscription::getRequestedDailyQuota, sub.getRequestedDailyQuota())
                    .set(Subscription::getQuotaMode, sub.getQuotaMode())
                    .set(Subscription::getStatus, sub.getStatus())
                    .set(Subscription::getApprovedQps, sub.getApprovedQps())
                    .set(Subscription::getApprovedDailyQuota, sub.getApprovedDailyQuota())
                    .set(Subscription::getApprovedMonthlyQuota, sub.getApprovedMonthlyQuota())
                    .set(Subscription::getApproverId, sub.getApproverId())
                    .set(Subscription::getApprovalComment, sub.getApprovalComment())
                    .set(Subscription::getApprovedAt, sub.getApprovedAt())
                    .set(Subscription::getCreatedBy, operatorId));
            if (updated != 1) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Subscription changed concurrently; reload and retry");
            }
        }
        if ("APPROVED".equals(sub.getStatus())) {
            syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "UPSERT");
        }
        return subscriptionMapper.selectById(sub.getId());
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription approve(Long subscriptionId,
                                Integer approvedQps,
                                Long approvedDailyQuota,
                                Long approvedMonthlyQuota,
                                boolean unlimitedQps,
                                boolean unlimitedDailyQuota,
                                boolean unlimitedMonthlyQuota,
                                String quotaMode,
                                String comment,
                                Long approverId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + subscriptionId);
        }
        if ("REVOKED".equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "REVOKED subscriptions cannot be approved again; submit a new Subscription");
        }
        Integer finalQps = resolvePositiveOrExplicitUnlimited("approvedQps", approvedQps, unlimitedQps);
        Long finalDaily = resolvePositiveOrExplicitUnlimited("approvedDailyQuota", approvedDailyQuota, unlimitedDailyQuota);
        Long finalMonthly = resolvePositiveOrExplicitUnlimited("approvedMonthlyQuota", approvedMonthlyQuota, unlimitedMonthlyQuota);
        if (finalDaily != null && finalMonthly != null && finalMonthly < finalDaily) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "approvedMonthlyQuota must be >= approvedDailyQuota");
        }

        String mode = (quotaMode != null && "HARD".equalsIgnoreCase(quotaMode)) ? "HARD" : "SOFT";
        LocalDateTime now = LocalDateTime.now();
        // Use explicit LambdaUpdateWrapper so NULL values (explicit unlimited) overwrite prior limits in MySQL!
        int updated = subscriptionMapper.update(null, new LambdaUpdateWrapper<Subscription>()
                .eq(Subscription::getId, subscriptionId)
                .eq(Subscription::getStatus, sub.getStatus())
                .set(Subscription::getStatus, "APPROVED")
                .set(Subscription::getQuotaMode, mode)
                .set(Subscription::getApprovedQps, finalQps)
                .set(Subscription::getApprovedDailyQuota, finalDaily)
                .set(Subscription::getApprovedMonthlyQuota, finalMonthly)
                .set(Subscription::getApproverId, approverId)
                .set(Subscription::getApprovalComment, comment)
                .set(Subscription::getApprovedAt, now));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Subscription status changed concurrently; reload and retry");
        }

        syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "UPSERT");
        return subscriptionMapper.selectById(subscriptionId);
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription reject(Long subscriptionId, String comment, Long approverId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found");
        if (!"PENDING".equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Only PENDING subscriptions can be rejected");
        }
        int updated = subscriptionMapper.update(null, new LambdaUpdateWrapper<Subscription>()
                .eq(Subscription::getId, subscriptionId)
                .eq(Subscription::getStatus, "PENDING")
                .set(Subscription::getStatus, "REJECTED")
                .set(Subscription::getApproverId, approverId)
                .set(Subscription::getApprovalComment, comment));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Subscription status changed concurrently; reload and retry");
        }
        return subscriptionMapper.selectById(subscriptionId);
    }

    @Transactional(rollbackFor = Exception.class)
    public Subscription revoke(Long subscriptionId, String comment, Long operatorId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + subscriptionId);
        }
        if ("REVOKED".equals(sub.getStatus()) || "REJECTED".equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Only PENDING or APPROVED subscriptions can be revoked, current status: " + sub.getStatus());
        }
        String currentStatus = sub.getStatus();
        int updated = subscriptionMapper.update(null, new LambdaUpdateWrapper<Subscription>()
                .eq(Subscription::getId, subscriptionId)
                .eq(Subscription::getStatus, currentStatus)
                .set(Subscription::getStatus, "REVOKED")
                .set(Subscription::getApproverId, operatorId)
                .set(Subscription::getApprovalComment, comment));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Subscription status changed concurrently; reload and retry");
        }

        syncPublisher.recordAndSchedulePublish("SUBSCRIPTION", sub.getId(), "REVOKE");
        return subscriptionMapper.selectById(subscriptionId);
    }

    private Integer resolvePositiveOrExplicitUnlimited(String field, Integer value, boolean explicitUnlimited) {
        if (explicitUnlimited) {
            return null;
        }
        if (value == null || value <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    field + " must be > 0 (or explicitly set unlimited flag)");
        }
        return value;
    }

    private Long resolvePositiveOrExplicitUnlimited(String field, Long value, boolean explicitUnlimited) {
        if (explicitUnlimited) {
            return null;
        }
        if (value == null || value <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    field + " must be > 0 (or explicitly set unlimited flag)");
        }
        return value;
    }
}
