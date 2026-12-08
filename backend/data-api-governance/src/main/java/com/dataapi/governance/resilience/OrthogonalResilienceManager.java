package com.dataapi.governance.resilience;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.DatasourceConnectivityException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.CircuitBreakerPolicy;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Orthogonal two-tier Resilience4j CircuitBreaker manager (ADR-0007):
 * - Outer Datasource CircuitBreaker: records ONLY infrastructure/connectivity failures
 *   (DatasourceConnectivityException); slow-call detection is DISABLED and QueryTimeout/SQL errors are ignored.
 * - Inner Data API CircuitBreaker: records per-API query timeouts, execution errors, AND slow calls;
 *   explicitly ignores DatasourceConnectivityException and concurrency/drain rejections.
 */
@Slf4j
public class OrthogonalResilienceManager {

    private final ConcurrentHashMap<Long, BreakerEntry> datasourceBreakers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, BreakerEntry> apiBreakers = new ConcurrentHashMap<>();

    private record BreakerEntry(CircuitBreaker breaker, String signature) {
    }

    public <T> T execute(Long datasourceId,
                         CircuitBreakerPolicy dsPolicy,
                         Long apiId,
                         CircuitBreakerPolicy apiPolicy,
                         Supplier<T> originSupplier) {
        boolean dsExplicitlyDisabled = dsPolicy != null && Integer.valueOf(0).equals(dsPolicy.getEnabled());
        boolean apiExplicitlyDisabled = apiPolicy != null && Integer.valueOf(0).equals(apiPolicy.getEnabled());

        Supplier<T> innerDecorated;
        if (apiExplicitlyDisabled) {
            innerDecorated = originSupplier;
        } else {
            CircuitBreaker apiBreaker = getOrCreateApiBreaker(apiId, apiPolicy);
            innerDecorated = () -> {
                try {
                    return apiBreaker.executeSupplier(originSupplier);
                } catch (CallNotPermittedException e) {
                    throw new BusinessException(ErrorCode.API_CIRCUIT_OPEN,
                            "Data API circuit breaker is OPEN for apiId=" + apiId, e);
                }
            };
        }

        if (dsExplicitlyDisabled) {
            return innerDecorated.get();
        }
        CircuitBreaker dsBreaker = getOrCreateDatasourceBreaker(datasourceId, dsPolicy);
        try {
            return dsBreaker.executeSupplier(innerDecorated);
        } catch (CallNotPermittedException e) {
            throw new BusinessException(ErrorCode.DS_CIRCUIT_OPEN,
                    "Datasource circuit breaker is OPEN for datasourceId=" + datasourceId, e);
        }
    }

    public CircuitBreaker.State getDatasourceState(Long datasourceId) {
        BreakerEntry entry = datasourceBreakers.get(datasourceId);
        return entry != null ? entry.breaker().getState() : CircuitBreaker.State.CLOSED;
    }

    public CircuitBreaker.State getApiState(Long apiId) {
        BreakerEntry entry = apiBreakers.get(apiId);
        return entry != null ? entry.breaker().getState() : CircuitBreaker.State.CLOSED;
    }

    public void invalidate(String targetType, Long targetId) {
        if ("DATASOURCE".equalsIgnoreCase(targetType)) {
            datasourceBreakers.remove(targetId);
        } else if ("DATA_API".equalsIgnoreCase(targetType)) {
            apiBreakers.remove(targetId);
        }
    }

    private CircuitBreaker getOrCreateDatasourceBreaker(Long datasourceId, CircuitBreakerPolicy policy) {
        String sig = signatureOf(policy);
        return datasourceBreakers.compute(datasourceId, (id, existing) -> {
            if (existing != null && existing.signature().equals(sig)) {
                return existing;
            }
            CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                    .slidingWindowType(resolveWindowType(policy))
                    .slidingWindowSize(policy != null && policy.getSlidingWindowSize() != null ? policy.getSlidingWindowSize() : 20)
                    .minimumNumberOfCalls(policy != null && policy.getMinimumNumberOfCalls() != null ? policy.getMinimumNumberOfCalls() : 10)
                    .failureRateThreshold(policy != null && policy.getFailureRateThreshold() != null ? policy.getFailureRateThreshold().floatValue() : 50.0f)
                    // Explicitly DISABLE slow-call detection on Datasource layer (ADR-0007)
                    .slowCallRateThreshold(100.0f)
                    .slowCallDurationThreshold(Duration.ofHours(24))
                    .waitDurationInOpenState(Duration.ofMillis(policy != null && policy.getWaitDurationInOpenMs() != null ? policy.getWaitDurationInOpenMs() : 30_000))
                    .permittedNumberOfCallsInHalfOpenState(policy != null && policy.getPermittedCallsInHalfOpen() != null ? policy.getPermittedCallsInHalfOpen() : 5)
                    .recordException(t -> t instanceof DatasourceConnectivityException)
                    .build();
            return new BreakerEntry(CircuitBreaker.of("ds-" + datasourceId, config), sig);
        }).breaker();
    }

    private CircuitBreaker getOrCreateApiBreaker(Long apiId, CircuitBreakerPolicy policy) {
        String sig = signatureOf(policy);
        return apiBreakers.compute(apiId, (id, existing) -> {
            if (existing != null && existing.signature().equals(sig)) {
                return existing;
            }
            float slowRate = policy != null && policy.getSlowCallRateThreshold() != null
                    ? policy.getSlowCallRateThreshold().floatValue()
                    : 60.0f;
            long slowMs = policy != null && policy.getSlowCallDurationMs() != null
                    ? policy.getSlowCallDurationMs()
                    : 3000L;

            CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                    .slidingWindowType(resolveWindowType(policy))
                    .slidingWindowSize(policy != null && policy.getSlidingWindowSize() != null ? policy.getSlidingWindowSize() : 20)
                    .minimumNumberOfCalls(policy != null && policy.getMinimumNumberOfCalls() != null ? policy.getMinimumNumberOfCalls() : 10)
                    .failureRateThreshold(policy != null && policy.getFailureRateThreshold() != null ? policy.getFailureRateThreshold().floatValue() : 50.0f)
                    .slowCallRateThreshold(slowRate)
                    .slowCallDurationThreshold(Duration.ofMillis(slowMs))
                    .waitDurationInOpenState(Duration.ofMillis(policy != null && policy.getWaitDurationInOpenMs() != null ? policy.getWaitDurationInOpenMs() : 30_000))
                    .permittedNumberOfCallsInHalfOpenState(policy != null && policy.getPermittedCallsInHalfOpen() != null ? policy.getPermittedCallsInHalfOpen() : 5)
                    .recordException(OrthogonalResilienceManager::isApiExecutionFailure)
                    .ignoreException(OrthogonalResilienceManager::isIgnoredByApiBreaker)
                    .build();
            return new BreakerEntry(CircuitBreaker.of("api-" + apiId, config), sig);
        }).breaker();
    }

    private static boolean isApiExecutionFailure(Throwable t) {
        if (t instanceof BusinessException be) {
            ErrorCode ec = be.getErrorCode();
            return ec == ErrorCode.QUERY_TIMEOUT || ec == ErrorCode.INTERNAL_ERROR;
        }
        return !(t instanceof DatasourceConnectivityException) && !(t instanceof CallNotPermittedException);
    }

    private static boolean isIgnoredByApiBreaker(Throwable t) {
        if (t instanceof DatasourceConnectivityException || t instanceof CallNotPermittedException) {
            return true;
        }
        if (t instanceof BusinessException be) {
            ErrorCode ec = be.getErrorCode();
            return ec == ErrorCode.DS_CIRCUIT_OPEN
                    || ec == ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED
                    || ec == ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE
                    || ec == ErrorCode.ENDPOINT_DRAINING
                    || ec == ErrorCode.PARAM_INVALID
                    || ec == ErrorCode.DATASET_NOT_ALLOWED;
        }
        return false;
    }

    private CircuitBreakerConfig.SlidingWindowType resolveWindowType(CircuitBreakerPolicy policy) {
        if (policy != null && "TIME_BASED".equalsIgnoreCase(policy.getSlidingWindowType())) {
            return CircuitBreakerConfig.SlidingWindowType.TIME_BASED;
        }
        return CircuitBreakerConfig.SlidingWindowType.COUNT_BASED;
    }

    private String signatureOf(CircuitBreakerPolicy p) {
        if (p == null) return "default";
        return p.getSlidingWindowType() + "|" + p.getSlidingWindowSize() + "|" + p.getMinimumNumberOfCalls()
                + "|" + p.getFailureRateThreshold() + "|" + p.getSlowCallRateThreshold() + "|" + p.getSlowCallDurationMs()
                + "|" + p.getWaitDurationInOpenMs() + "|" + p.getPermittedCallsInHalfOpen() + "|" + p.getEnabled();
    }
}
