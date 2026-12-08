package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.domain.entity.CircuitBreakerPolicy;
import com.dataapi.domain.entity.RateLimitPolicy;
import com.dataapi.domain.mapper.CircuitBreakerPolicyMapper;
import com.dataapi.domain.mapper.RateLimitPolicyMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

/**
 * Manages pure-QPS RateLimitPolicies and orthogonal two-tier CircuitBreakerPolicies (ADR-0007).
 * Explicitly forbids configuring slow-call thresholds on DATASOURCE target type.
 */
@Service
@RequiredArgsConstructor
public class GovernancePolicyService {

    private final RateLimitPolicyMapper rateLimitPolicyMapper;
    private final CircuitBreakerPolicyMapper circuitBreakerPolicyMapper;
    private final TransactionalSyncPublisher syncPublisher;

    public List<RateLimitPolicy> listRateLimitPolicies() {
        return rateLimitPolicyMapper.selectList(new LambdaQueryWrapper<RateLimitPolicy>().orderByDesc(RateLimitPolicy::getId));
    }

    public List<CircuitBreakerPolicy> listCircuitBreakerPolicies() {
        return circuitBreakerPolicyMapper.selectList(new LambdaQueryWrapper<CircuitBreakerPolicy>().orderByDesc(CircuitBreakerPolicy::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public RateLimitPolicy upsertRateLimit(Long workspaceId, String targetType, Long targetId,
                                           int qpsLimit, int burstCapacity, boolean enabled, Long operatorId) {
        String normalizedType = targetType.toUpperCase(Locale.ROOT);
        RateLimitPolicy existing = rateLimitPolicyMapper.selectOne(new LambdaQueryWrapper<RateLimitPolicy>()
                .eq(RateLimitPolicy::getTargetType, normalizedType)
                .eq(RateLimitPolicy::getTargetId, targetId));
        if (existing == null) {
            RateLimitPolicy p = new RateLimitPolicy();
            p.setWorkspaceId(workspaceId);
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
        if ("DATASOURCE".equals(normalizedType) && (slowCallRateThreshold != null || slowCallDurationMs != null)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "DATASOURCE circuit breaker strictly forbids slow-call thresholds; configure slow-call limits on DATA_API instead (ADR-0007)");
        }

        CircuitBreakerPolicy existing = circuitBreakerPolicyMapper.selectOne(new LambdaQueryWrapper<CircuitBreakerPolicy>()
                .eq(CircuitBreakerPolicy::getTargetType, normalizedType)
                .eq(CircuitBreakerPolicy::getTargetId, targetId));

        CircuitBreakerPolicy target = existing != null ? existing : new CircuitBreakerPolicy();
        target.setWorkspaceId(workspaceId);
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
}
