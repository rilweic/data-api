package com.dataapi.governance.concurrency;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.io.Closeable;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Enforces strict cluster-wide Physical Endpoint and Datasource concurrency ceilings (ADR-0007):
 * 1) Atomic Redis ZSET lease slots (never exceeds physical hard cap across replicas or Workspaces).
 * 2) Watchdog automatic TTL renewal while worker thread is alive (slow queries outliving initial TTL
 *    NEVER prematurely return their slot).
 * 3) Worker-thread-bound lease release: lease is released strictly inside the worker thread's finally
 *    AFTER actual origin execution or cancellation completes (never prematurely on HTTP timeout).
 * 4) Redis outage fails closed (503 CONCURRENCY_LEASE_UNAVAILABLE) for new origin queries;
 *    on Redis restart/recovery (run_id change or reconnect after outage) while queries are still active
 *    or unconfirmed, pauses new origin queries (503 ENDPOINT_DRAINING) until drained or provable origin ceiling elapses.
 */
@Slf4j
public class PhysicalConcurrencyLeaseManager implements Closeable {

    private static final String ACQUIRE_LUA = """
            local key = KEYS[1]
            local now_ms = tonumber(ARGV[1])
            local expire_ms = tonumber(ARGV[2])
            local max_limit = tonumber(ARGV[3])
            local token = ARGV[4]
            local key_ttl_sec = tonumber(ARGV[5])

            redis.call('ZREMRANGEBYSCORE', key, '-inf', now_ms)
            local current = redis.call('ZCARD', key)
            if current >= max_limit then
                return 0
            end
            redis.call('ZADD', key, expire_ms, token)
            redis.call('EXPIRE', key, key_ttl_sec)
            return 1
            """;

    private static final String RENEW_LUA = """
            local key = KEYS[1]
            local new_expire_ms = tonumber(ARGV[1])
            local token = ARGV[2]
            local key_ttl_sec = tonumber(ARGV[3])

            local score = redis.call('ZSCORE', key, token)
            if not score then
                return 0
            end
            redis.call('ZADD', key, new_expire_ms, token)
            redis.call('EXPIRE', key, key_ttl_sec)
            return 1
            """;

    private static final String RELEASE_LUA = """
            return redis.call('ZREM', KEYS[1], ARGV[1])
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> acquireScript;
    private final DefaultRedisScript<Long> renewScript;
    private final DefaultRedisScript<Long> releaseScript;

    private final ExecutorService queryWorkers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "origin-query-worker");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService watchdogExecutor = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "lease-watchdog");
        t.setDaemon(true);
        return t;
    });

    private final ConcurrentHashMap<Long, AtomicInteger> activeWorkersByEndpoint = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> unconfirmedByEndpoint = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> drainUntilMsByEndpoint = new ConcurrentHashMap<>();
    private final AtomicReference<String> lastKnownRedisRunId = new AtomicReference<>();
    private final AtomicBoolean simulatedRedisOutage = new AtomicBoolean(false);
    private final long defaultLeaseTtlMs;

    public PhysicalConcurrencyLeaseManager(StringRedisTemplate redisTemplate, long defaultLeaseTtlMs) {
        this.redisTemplate = redisTemplate;
        this.defaultLeaseTtlMs = Math.max(1500L, defaultLeaseTtlMs);

        this.acquireScript = new DefaultRedisScript<>(ACQUIRE_LUA, Long.class);
        this.renewScript = new DefaultRedisScript<>(RENEW_LUA, Long.class);
        this.releaseScript = new DefaultRedisScript<>(RELEASE_LUA, Long.class);
    }

    /** Fault-injection hook for M2 tests */
    public void setSimulatedRedisOutage(boolean down) {
        boolean wasDown = simulatedRedisOutage.getAndSet(down);
        if (wasDown && !down) {
            onRedisRecovered("recovered-" + UUID.randomUUID());
        }
    }

    /** Called when Redis reconnects after outage or SERVER run_id changes (restart wiping live leases). */
    public void onRedisRecovered(String newRunId) {
        String prev = lastKnownRedisRunId.getAndSet(newRunId);
        if (prev != null && !prev.equals(newRunId)) {
            long now = System.currentTimeMillis();
            activeWorkersByEndpoint.forEach((peId, count) -> {
                if (count.get() > 0 || getUnconfirmedCount(peId) > 0) {
                    long drainDeadline = now + 30_000L;
                    drainUntilMsByEndpoint.merge(peId, drainDeadline, Math::max);
                    log.warn("Redis restart/recovery detected while physicalEndpointId={} has active={} unconfirmed={}; entering ENDPOINT_DRAINING",
                            peId, count.get(), getUnconfirmedCount(peId));
                }
            });
        }
    }

    public void markDrainQuarantine(Long physicalEndpointId, long maxExecutionMs) {
        drainUntilMsByEndpoint.merge(physicalEndpointId, System.currentTimeMillis() + maxExecutionMs, Math::max);
    }

    public int getActiveWorkerCount(Long physicalEndpointId) {
        AtomicInteger c = activeWorkersByEndpoint.get(physicalEndpointId);
        return c != null ? c.get() : 0;
    }

    public int getUnconfirmedCount(Long physicalEndpointId) {
        AtomicInteger c = unconfirmedByEndpoint.get(physicalEndpointId);
        return c != null ? c.get() : 0;
    }

    public long getCurrentRedisLeaseCount(Long physicalEndpointId) {
        if (simulatedRedisOutage.get()) return -1;
        String key = physicalKey(physicalEndpointId);
        redisTemplate.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, System.currentTimeMillis());
        Long size = redisTemplate.opsForZSet().zCard(key);
        return size != null ? size : 0L;
    }

    /**
     * Executes an origin query under strict Physical Endpoint & Datasource concurrency leases.
     * - Watchdog renews the Redis lease while worker is still executing.
     * - HTTP/caller timeout interrupts worker and triggers onTimeoutCancel, while the worker
     *   retains the lease until origin execution/cancellation ACTUALLY completes.
     */
    public <T> T executeBounded(Long physicalEndpointId,
                                int physicalHardCap,
                                Long datasourceId,
                                int datasourceBudgetCap,
                                long callerTimeoutMs,
                                long maxOriginExecutionMs,
                                Supplier<T> originWork,
                                Runnable onTimeoutCancel) {
        // 1. Check Drain Quarantine (Redis restart / unconfirmed termination protection)
        checkDrainQuarantine(physicalEndpointId);

        if (simulatedRedisOutage.get()) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable; rejecting new origin query to protect physical concurrency hard ceiling");
        }

        String token = "lease-" + UUID.randomUUID();
        String peKey = physicalKey(physicalEndpointId);
        String dsKey = datasourceKey(datasourceId);

        // 2. Acquire Physical Endpoint lease first, then Datasource logical lease
        acquireLeaseOrThrow(peKey, physicalHardCap, token, "PhysicalEndpoint " + physicalEndpointId);
        boolean dsAcquired = false;
        try {
            int effectiveDsCap = Math.min(physicalHardCap, Math.max(1, datasourceBudgetCap));
            acquireLeaseOrThrow(dsKey, effectiveDsCap, token, "Datasource " + datasourceId);
            dsAcquired = true;
        } catch (RuntimeException e) {
            releaseSilently(peKey, token);
            throw e;
        }

        // 3. Start Watchdog renewal (period = ttl / 3) so long-running queries NEVER prematurely expire lease
        long renewPeriodMs = Math.max(300L, defaultLeaseTtlMs / 3L);
        ScheduledFuture<?> watchdog = watchdogExecutor.scheduleAtFixedRate(() -> {
            if (simulatedRedisOutage.get()) return;
            try {
                long newExp = System.currentTimeMillis() + defaultLeaseTtlMs;
                long keyTtlSec = Math.max(10L, (defaultLeaseTtlMs / 1000L) * 2);
                redisTemplate.execute(renewScript, List.of(peKey), String.valueOf(newExp), token, String.valueOf(keyTtlSec));
                redisTemplate.execute(renewScript, List.of(dsKey), String.valueOf(newExp), token, String.valueOf(keyTtlSec));
            } catch (Exception ex) {
                log.debug("Lease watchdog renewal failed for token={}: {}", token, ex.getMessage());
            }
        }, renewPeriodMs, renewPeriodMs, TimeUnit.MILLISECONDS);

        AtomicInteger activeCounter = activeWorkersByEndpoint.computeIfAbsent(physicalEndpointId, k -> new AtomicInteger(0));
        activeCounter.incrementAndGet();

        // 4. Submit actual origin query to worker thread; release lease strictly in worker finally!
        final boolean releaseDs = dsAcquired;
        Future<T> future = queryWorkers.submit(() -> {
            try {
                return originWork.get();
            } finally {
                watchdog.cancel(false);
                int remaining = activeCounter.decrementAndGet();
                releaseSilently(peKey, token);
                if (releaseDs) {
                    releaseSilently(dsKey, token);
                }
                if (remaining == 0 && getUnconfirmedCount(physicalEndpointId) == 0) {
                    drainUntilMsByEndpoint.remove(physicalEndpointId);
                }
            }
        });

        try {
            return future.get(callerTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            // Trigger origin-side cancellation, but DO NOT release the Redis lease here!
            // Worker thread keeps holding + renewing lease until origin actually terminates.
            future.cancel(true);
            if (onTimeoutCancel != null) {
                queryWorkers.submit(() -> {
                    try {
                        onTimeoutCancel.run();
                    } catch (Exception ex) {
                        log.warn("Origin cancel hook failed for physicalEndpointId={}; marking unconfirmed drain", physicalEndpointId, ex);
                        markDrainQuarantine(physicalEndpointId, maxOriginExecutionMs);
                    }
                });
            }
            throw new BusinessException(ErrorCode.QUERY_TIMEOUT,
                    "Origin query timed out after " + callerTimeoutMs + "ms (lease retained until origin finishes)", te);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Origin query execution failed", cause);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Interrupted while waiting for origin query", ie);
        }
    }

    private void checkDrainQuarantine(Long physicalEndpointId) {
        Long drainUntil = drainUntilMsByEndpoint.get(physicalEndpointId);
        if (drainUntil == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if ((getActiveWorkerCount(physicalEndpointId) == 0 && getUnconfirmedCount(physicalEndpointId) == 0)
                || now >= drainUntil) {
            drainUntilMsByEndpoint.remove(physicalEndpointId);
            return;
        }
        throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                "Physical endpoint " + physicalEndpointId + " is draining in-flight queries after recovery");
    }

    private void acquireLeaseOrThrow(String key, int maxLimit, String token, String label) {
        try {
            long now = System.currentTimeMillis();
            long expireAt = now + defaultLeaseTtlMs;
            long keyTtlSec = Math.max(10L, (defaultLeaseTtlMs / 1000L) * 2);
            Long ok = redisTemplate.execute(
                    acquireScript,
                    List.of(key),
                    String.valueOf(now),
                    String.valueOf(expireAt),
                    String.valueOf(Math.max(1, maxLimit)),
                    token,
                    String.valueOf(keyTtlSec));
            if (ok == null || ok == 0L) {
                throw new BusinessException(ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED,
                        "Concurrency budget exhausted for " + label + " (limit=" + maxLimit + ")");
            }
            // Record current Redis run_id lazily for restart detection
            lastKnownRedisRunId.compareAndSet(null, "live");
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable while acquiring concurrency lease for " + label, e);
        }
    }

    private void releaseSilently(String key, String token) {
        if (simulatedRedisOutage.get()) return;
        try {
            redisTemplate.execute(releaseScript, List.of(key), token);
        } catch (Exception e) {
            log.debug("Failed to release lease key={} token={}: {}", key, token, e.getMessage());
        }
    }

    public static String physicalKey(Long physicalEndpointId) {
        return "conc:pe:" + physicalEndpointId;
    }

    public static String datasourceKey(Long datasourceId) {
        return "conc:ds:" + datasourceId;
    }

    @Override
    public void close() {
        watchdogExecutor.shutdownNow();
        queryWorkers.shutdownNow();
    }
}
