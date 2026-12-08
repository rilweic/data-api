package com.dataapi.governance.ratelimit;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.PhysicalEndpoint;
import com.dataapi.domain.entity.RateLimitPolicy;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.domain.sync.RuntimeSnapshot;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Five-tier distributed QPS token-bucket rate limiter (PhysicalEndpoint -> Datasource -> DataAPI -> App -> Subscription).
 * Uses atomic Redis+Lua token bucket in normal mode, gracefully falling back to replica-scaled local Bucket4j
 * buckets if Redis is unreachable (ADR-0004, ADR-0008).
 */
@Slf4j
public class DistributedRateLimitService {

    /**
     * Atomic Redis Lua token bucket (millisecond precision).
     * KEYS[1] = bucket hash key
     * ARGV[1] = capacity (burst)
     * ARGV[2] = refill_rate_per_sec
     * ARGV[3] = now_ms
     * ARGV[4] = requested_tokens
     * Returns {allowed (1|0), remaining_floor, retry_after_ms}
     */
    private static final String TOKEN_BUCKET_LUA = """
            local key = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local now_ms = tonumber(ARGV[3])
            local requested = tonumber(ARGV[4])

            local data = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local last_ts = tonumber(data[2])

            if tokens == nil or last_ts == nil then
                tokens = capacity
                last_ts = now_ms
            else
                local elapsed = math.max(0, now_ms - last_ts)
                local refilled = (elapsed / 1000.0) * rate
                tokens = math.min(capacity, tokens + refilled)
                last_ts = now_ms
            end

            local allowed = 0
            local retry_ms = 0
            if tokens >= requested then
                tokens = tokens - requested
                allowed = 1
            else
                local deficit = requested - tokens
                retry_ms = math.ceil((deficit / rate) * 1000.0)
            end

            redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts', tostring(last_ts))
            local ttl_sec = math.max(2, math.ceil((capacity / rate) * 2))
            redis.call('EXPIRE', key, ttl_sec)
            return {allowed, math.floor(tokens), retry_ms}
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> tokenBucketScript;
    private final ConcurrentHashMap<String, BucketEntry> localFallbackBuckets = new ConcurrentHashMap<>();

    private record BucketEntry(Bucket bucket, int qps, int burst) {
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class RateLimitDecision {
        private boolean allowed;
        private String rejectedTier;
        private int limit;
        private long remaining;
        private long retryAfterSeconds;
    }

    public DistributedRateLimitService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.tokenBucketScript = new DefaultRedisScript<>();
        this.tokenBucketScript.setScriptText(TOKEN_BUCKET_LUA);
        this.tokenBucketScript.setResultType(List.class);
    }

    /**
     * Checks all 5 tiers before touching Subscription Quota so 429 NEVER burns caller quota.
     */
    public RateLimitDecision checkAllTiers(RuntimeSnapshot snapshot,
                                           Long physicalEndpointId,
                                           Long datasourceId,
                                           Long apiId,
                                           Long appId,
                                           Subscription subscription,
                                           int activeReplicaCount) {
        long minRemaining = Long.MAX_VALUE;
        int tightestLimit = Integer.MAX_VALUE;

        // 1. Physical Endpoint ceiling
        PhysicalEndpoint pe = snapshot.getPhysicalEndpointsById().get(physicalEndpointId);
        if (pe != null && pe.getMaxClusterQps() != null && pe.getMaxClusterQps() > 0) {
            RateLimitPolicy pePolicy = snapshot.getRateLimitPolicies()
                    .get(RuntimeSnapshot.policyKey("PHYSICAL_ENDPOINT", physicalEndpointId));
            int qps = pePolicy != null ? Math.min(pePolicy.getQpsLimit(), pe.getMaxClusterQps()) : pe.getMaxClusterQps();
            int burst = pePolicy != null ? Math.max(qps, pePolicy.getBurstCapacity()) : qps;
            RateLimitDecision d = tryConsume("PHYSICAL_ENDPOINT", "rl:pe:" + physicalEndpointId, qps, burst, activeReplicaCount);
            if (!d.isAllowed()) return d;
            minRemaining = Math.min(minRemaining, d.getRemaining());
            tightestLimit = Math.min(tightestLimit, qps);
        }

        // 2. Datasource tier
        RateLimitPolicy dsPolicy = snapshot.getRateLimitPolicies().get(RuntimeSnapshot.policyKey("DATASOURCE", datasourceId));
        if (dsPolicy != null && dsPolicy.getQpsLimit() > 0) {
            RateLimitDecision d = tryConsume("DATASOURCE", "rl:ds:" + datasourceId,
                    dsPolicy.getQpsLimit(), Math.max(dsPolicy.getQpsLimit(), dsPolicy.getBurstCapacity()), activeReplicaCount);
            if (!d.isAllowed()) return d;
            minRemaining = Math.min(minRemaining, d.getRemaining());
            tightestLimit = Math.min(tightestLimit, dsPolicy.getQpsLimit());
        }

        // 3. Data API tier
        RateLimitPolicy apiPolicy = snapshot.getRateLimitPolicies().get(RuntimeSnapshot.policyKey("DATA_API", apiId));
        if (apiPolicy != null && apiPolicy.getQpsLimit() > 0) {
            RateLimitDecision d = tryConsume("DATA_API", "rl:api:" + apiId,
                    apiPolicy.getQpsLimit(), Math.max(apiPolicy.getQpsLimit(), apiPolicy.getBurstCapacity()), activeReplicaCount);
            if (!d.isAllowed()) return d;
            minRemaining = Math.min(minRemaining, d.getRemaining());
            tightestLimit = Math.min(tightestLimit, apiPolicy.getQpsLimit());
        }

        // 4. Consumer App tier
        if (appId != null) {
            RateLimitPolicy appPolicy = snapshot.getRateLimitPolicies().get(RuntimeSnapshot.policyKey("CONSUMER_APP", appId));
            if (appPolicy != null && appPolicy.getQpsLimit() > 0) {
                RateLimitDecision d = tryConsume("CONSUMER_APP", "rl:app:" + appId,
                        appPolicy.getQpsLimit(), Math.max(appPolicy.getQpsLimit(), appPolicy.getBurstCapacity()), activeReplicaCount);
                if (!d.isAllowed()) return d;
                minRemaining = Math.min(minRemaining, d.getRemaining());
                tightestLimit = Math.min(tightestLimit, appPolicy.getQpsLimit());
            }
        }

        // 5. Subscription tier (from Subscription approvedQps or explicit SUBSCRIPTION RateLimitPolicy)
        if (subscription != null) {
            RateLimitPolicy subPolicy = snapshot.getRateLimitPolicies()
                    .get(RuntimeSnapshot.policyKey("SUBSCRIPTION", subscription.getId()));
            Integer subQps = subPolicy != null ? subPolicy.getQpsLimit() : subscription.getApprovedQps();
            if (subQps != null && subQps > 0) {
                int burst = subPolicy != null ? Math.max(subQps, subPolicy.getBurstCapacity()) : subQps;
                RateLimitDecision d = tryConsume("SUBSCRIPTION", "rl:sub:" + subscription.getId(), subQps, burst, activeReplicaCount);
                if (!d.isAllowed()) return d;
                minRemaining = Math.min(minRemaining, d.getRemaining());
                tightestLimit = Math.min(tightestLimit, subQps);
            }
        }

        return RateLimitDecision.builder()
                .allowed(true)
                .limit(tightestLimit == Integer.MAX_VALUE ? 0 : tightestLimit)
                .remaining(minRemaining == Long.MAX_VALUE ? 0 : minRemaining)
                .retryAfterSeconds(0)
                .build();
    }

    @SuppressWarnings("unchecked")
    public RateLimitDecision tryConsume(String tier, String key, int qps, int burst, int activeReplicaCount) {
        try {
            List<Object> res = redisTemplate.execute(
                    tokenBucketScript,
                    List.of(key),
                    String.valueOf(Math.max(1, burst)),
                    String.valueOf(Math.max(1, qps)),
                    String.valueOf(System.currentTimeMillis()),
                    "1");
            if (res != null && res.size() >= 3) {
                boolean allowed = ((Number) res.get(0)).longValue() == 1L;
                long remaining = ((Number) res.get(1)).longValue();
                long retryMs = ((Number) res.get(2)).longValue();
                return RateLimitDecision.builder()
                        .allowed(allowed)
                        .rejectedTier(allowed ? null : tier)
                        .limit(qps)
                        .remaining(remaining)
                        .retryAfterSeconds(allowed ? 0 : Math.max(1, (long) Math.ceil(retryMs / 1000.0)))
                        .build();
            }
        } catch (Exception e) {
            log.warn("Redis rate limit failed for key={}; degrading to local Bucket4j (replicas={})", key, activeReplicaCount);
        }
        return tryConsumeLocalFallback(tier, key, qps, burst, Math.max(1, activeReplicaCount));
    }

    private RateLimitDecision tryConsumeLocalFallback(String tier, String key, int globalQps, int globalBurst, int replicas) {
        int localQps = Math.max(1, globalQps / replicas);
        int localBurst = Math.max(localQps, globalBurst / replicas);
        BucketEntry entry = localFallbackBuckets.compute(key, (k, existing) -> {
            if (existing != null && existing.qps() == localQps && existing.burst() == localBurst) {
                return existing;
            }
            Bandwidth limit = Bandwidth.builder()
                    .capacity(localBurst)
                    .refillGreedy(localQps, Duration.ofSeconds(1))
                    .build();
            return new BucketEntry(Bucket.builder().addLimit(limit).build(), localQps, localBurst);
        });
        ConsumptionProbe probe = entry.bucket().tryConsumeAndReturnRemaining(1);
        long retrySec = probe.isConsumed() ? 0 : Math.max(1, (long) Math.ceil(probe.getNanosToWaitForRefill() / 1_000_000_000.0));
        return RateLimitDecision.builder()
                .allowed(probe.isConsumed())
                .rejectedTier(probe.isConsumed() ? null : tier)
                .limit(localQps)
                .remaining(probe.getRemainingTokens())
                .retryAfterSeconds(retrySec)
                .build();
    }

    public void enforceOrThrow(RateLimitDecision decision) {
        if (!decision.isAllowed()) {
            throw new BusinessException(ErrorCode.RATE_LIMIT_EXCEEDED,
                    "Rate limit exceeded on tier " + decision.getRejectedTier() + " (limit=" + decision.getLimit() + "/s)");
        }
    }
}
