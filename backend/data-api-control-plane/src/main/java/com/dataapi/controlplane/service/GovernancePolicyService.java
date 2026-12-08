package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.domain.entity.CircuitBreakerPolicy;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.RateLimitPolicy;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.domain.mapper.CircuitBreakerPolicyMapper;
import com.dataapi.domain.mapper.ConsumerAppMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.dataapi.domain.mapper.PhysicalEndpointMapper;
import com.dataapi.domain.mapper.RateLimitPolicyMapper;
import com.dataapi.domain.mapper.SubscriptionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Manages pure-QPS RateLimitPolicies and orthogonal two-tier CircuitBreakerPolicies (ADR-0007).
 * Resolves true target ownership on the server so callers cannot spoof workspaceId across workspaces.
 */
@Service
@RequiredArgsConstructor
public class GovernancePolicyService {

    private final RateLimitPolicyMapper rateLimitPolicyMapper;
    private final CircuitBreakerPolicyMapper circuitBreakerPolicyMapper;
    private final DatasourceMapper datasourceMapper;
    private final DataApiMapper dataApiMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final TransactionalSyncPublisher syncPublisher;

    public List<RateLimitPolicy> listRateLimitPolicies() {
        return listRateLimitPolicies(null);
    }

    public List<RateLimitPolicy> listRateLimitPolicies(Set<Long> allowedWorkspaceIds) {
        if (allowedWorkspaceIds != null && allowedWorkspaceIds.isEmpty()) {
            return List.of();
        }
        LambdaQueryWrapper<RateLimitPolicy> qw = new LambdaQueryWrapper<RateLimitPolicy>()
                .orderByDesc(RateLimitPolicy::getId);
        if (allowedWorkspaceIds != null) {
            qw.in(RateLimitPolicy::getWorkspaceId, allowedWorkspaceIds);
        }
        return rateLimitPolicyMapper.selectList(qw);
    }

    public List<CircuitBreakerPolicy> listCircuitBreakerPolicies() {
        return listCircuitBreakerPolicies(null);
    }

    public List<CircuitBreakerPolicy> listCircuitBreakerPolicies(Set<Long> allowedWorkspaceIds) {
        if (allowedWorkspaceIds != null && allowedWorkspaceIds.isEmpty()) {
            return List.of();
        }
        LambdaQueryWrapper<CircuitBreakerPolicy> qw = new LambdaQueryWrapper<CircuitBreakerPolicy>()
                .orderByDesc(CircuitBreakerPolicy::getId);
        if (allowedWorkspaceIds != null) {
            qw.in(CircuitBreakerPolicy::getWorkspaceId, allowedWorkspaceIds);
        }
        return circuitBreakerPolicyMapper.selectList(qw);
    }

    @Transactional(rollbackFor = Exception.class)
    public RateLimitPolicy upsertRateLimit(Long workspaceId, String targetType, Long targetId,
                                           int qpsLimit, int burstCapacity, boolean enabled, Long operatorId) {
        if (qpsLimit <= 0 || burstCapacity <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "qpsLimit and burstCapacity must be > 0");
        }
        String normalizedType = targetType.toUpperCase(Locale.ROOT);
        Long resolvedWorkspaceId = resolveAuthoritativeWorkspaceId(normalizedType, targetId, workspaceId);
        RateLimitPolicy existing = rateLimitPolicyMapper.selectOne(new LambdaQueryWrapper<RateLimitPolicy>()
                .eq(RateLimitPolicy::getTargetType, normalizedType)
                .eq(RateLimitPolicy::getTargetId, targetId));
        if (existing == null) {
            RateLimitPolicy p = new RateLimitPolicy();
            p.setWorkspaceId(resolvedWorkspaceId);
            p.setTargetType(normalizedType);
            p.setTargetId(targetId);
            p.setQpsLimit(qpsLimit);
            p.setBurstCapacity(Math.max(qpsLimit, burstCapacity));
            p.setEnabled(enabled ? 1 : 0);
            p.setCreatedBy(operatorId);
            rateLimitPolicyMapper.insert(p);
            syncPublisher.recordAndSchedulePublish("RATE_LIMIT", p.getId(), "UPSERT");
            return p;
        }
        existing.setWorkspaceId(resolvedWorkspaceId);
        existing.setQpsLimit(qpsLimit);
        existing.setBurstCapacity(Math.max(qpsLimit, burstCapacity));
        existing.setEnabled(enabled ? 1 : 0);
        rateLimitPolicyMapper.updateById(existing);
        syncPublisher.recordAndSchedulePublish("RATE_LIMIT", existing.getId(), "UPSERT");
        return existing;
    }

    @Transactional(rollbackFor = Exception.class)
    public CircuitBreakerPolicy upsertCircuitBreaker(Long workspaceId,
                                                     String targetType,
                                                     Long targetId,
                                                     String slidingWindowType,
                                                     int slidingWindowSize,
                                                     int minimumNumberOfCalls,
                                                     BigDecimal failureRateThreshold,
                                                     BigDecimal slowCallRateThreshold,
                                                     Integer slowCallDurationMs,
                                                     int waitDurationInOpenMs,
                                                     int permittedCallsInHalfOpen,
                                                     String fallbackType,
                                                     String fallbackPayload,
                                                     boolean enabled,
                                                     Long operatorId) {
        String normalizedType = targetType.toUpperCase(Locale.ROOT);
        if (!"DATASOURCE".equals(normalizedType) && !"DATA_API".equals(normalizedType)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Circuit breaker targetType must be DATASOURCE or DATA_API");
        }
        if ("DATASOURCE".equals(normalizedType) && (slowCallRateThreshold != null || slowCallDurationMs != null)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "DATASOURCE circuit breaker strictly forbids slow-call thresholds; configure slow-call limits on DATA_API instead (ADR-0007)");
        }
        Long resolvedWorkspaceId = resolveAuthoritativeWorkspaceId(normalizedType, targetId, workspaceId);

        CircuitBreakerPolicy existing = circuitBreakerPolicyMapper.selectOne(new LambdaQueryWrapper<CircuitBreakerPolicy>()
                .eq(CircuitBreakerPolicy::getTargetType, normalizedType)
                .eq(CircuitBreakerPolicy::getTargetId, targetId));

        CircuitBreakerPolicy target = existing != null ? existing : new CircuitBreakerPolicy();
        target.setWorkspaceId(resolvedWorkspaceId);
        target.setTargetType(normalizedType);
        target.setTargetId(targetId);
        target.setSlidingWindowType(slidingWindowType != null ? slidingWindowType : "COUNT_BASED");
        target.setSlidingWindowSize(slidingWindowSize);
        target.setMinimumNumberOfCalls(minimumNumberOfCalls);
        target.setFailureRateThreshold(failureRateThreshold != null ? failureRateThreshold : BigDecimal.valueOf(50.0));
        target.setSlowCallRateThreshold("DATA_API".equals(normalizedType) ? slowCallRateThreshold : null);
        target.setSlowCallDurationMs("DATA_API".equals(normalizedType) ? slowCallDurationMs : null);
        target.setWaitDurationInOpenMs(waitDurationInOpenMs);
        target.setPermittedCallsInHalfOpen(permittedCallsInHalfOpen);
        target.setFallbackType(fallbackType != null ? fallbackType : "FAIL_FAST");
        target.setFallbackPayload(fallbackPayload);
        target.setEnabled(enabled ? 1 : 0);

        if (existing == null) {
            target.setCreatedBy(operatorId);
            circuitBreakerPolicyMapper.insert(target);
        } else {
            circuitBreakerPolicyMapper.updateById(target);
        }
        syncPublisher.recordAndSchedulePublish("CIRCUIT_BREAKER", target.getId(), "UPSERT");
        return target;
    }

    private Long resolveAuthoritativeWorkspaceId(String normalizedType, Long targetId, Long callerWorkspaceId) {
        return switch (normalizedType) {
            case "PHYSICAL_ENDPOINT" -> {
                if (physicalEndpointMapper.selectById(targetId) == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "PhysicalEndpoint not found: " + targetId);
                }
                yield 0L;
            }
            case "CONSUMER_APP" -> {
                if (consumerAppMapper.selectById(targetId) == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "ConsumerApp not found: " + targetId);
                }
                yield 0L;
            }
            case "DATASOURCE" -> {
                DatasourceEntity ds = datasourceMapper.selectById(targetId);
                if (ds == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + targetId);
                }
                yield ds.getWorkspaceId();
            }
            case "DATA_API" -> {
                DataApi api = dataApiMapper.selectById(targetId);
                if (api == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "DataApi not found: " + targetId);
                }
                yield api.getWorkspaceId();
            }
            case "SUBSCRIPTION" -> {
                Subscription sub = subscriptionMapper.selectById(targetId);
                if (sub == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + targetId);
                }
                DataApi api = dataApiMapper.selectById(sub.getApiId());
                if (api == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "DataApi not found: " + sub.getApiId());
                }
                yield api.getWorkspaceId();
            }
            default -> throw new BusinessException(ErrorCode.PARAM_INVALID, "Unsupported governance targetType: " + normalizedType);
        };
    }
}
