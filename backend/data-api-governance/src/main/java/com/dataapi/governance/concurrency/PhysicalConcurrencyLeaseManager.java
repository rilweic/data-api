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
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Enforces strict cluster-wide Physical Endpoint and Datasource concurrency ceilings (ADR-0007):
 * 1) Single atomic same-slot Lua ({pe:id}) verifies Redis recovery epoch, checks shared drain gate,
 *    and acquires the concurrency slot together — eliminating TOCTOU races between recovery check and acquire.
 * 2) If Redis lost state (restart/flush) OR all replicas cold-started against a fresh Redis where
 *    unreachable/crashed replicas may still have active origin queries, the missing {pe:id}:epoch key
 *    atomically establishes a new epoch AND arms the shared {pe:id}:drain gate for maxOriginExecutionMs.
 * 3) Watchdog renews the slot TTL while verifying the lease token and epoch remain intact; any loss
 *    immediately arms the shared cluster-wide drain gate.
 * 4) Synchronous origin-termination confirmation runs INSIDE the worker thread's finally block on BOTH
 *    caller timeout AND abnormal worker exit (e.g. client disconnect) BEFORE releasing the lease.
 */
@Slf4j
public class PhysicalConcurrencyLeaseManager implements Closeable {

    /**
     * Same-slot atomic admission for Physical Endpoint:
     * KEYS[1] = conc:{pe:id}:slots
     * KEYS[2] = conc:{pe:id}:drain
     * KEYS[3] = conc:{pe:id}:epoch
     * ARGV[1] = now_ms
     * ARGV[2] = expire_ms
     * ARGV[3] = max_limit
     * ARGV[4] = token
     * ARGV[5] = key_ttl_sec
     * ARGV[6] = expected_epoch (empty string if cold-start)
     * ARGV[7] = new_epoch (generated candidate epoch if missing)
     * ARGV[8] = drain_ms (provable maxOriginExecutionMs ceiling)
     * ARGV[9] = local_active_workers
     *
     * Returns string "<code>:<epoch>":
     *   1  = acquired
     *   0  = concurrency budget exhausted
     *  -1  = shared drain quarantine active
     *  -2  = Redis epoch missing (restart/flush or cold-start on fresh Redis) -> armed shared drain atomically
     */
    private static final String ACQUIRE_PE_LUA = """
            local slotKey = KEYS[1]
            local drainKey = KEYS[2]
            local epochKey = KEYS[3]
            local now_ms = tonumber(ARGV[1])
            local expire_ms = tonumber(ARGV[2])
            local max_limit = tonumber(ARGV[3])
            local token = ARGV[4]
            local key_ttl_sec = tonumber(ARGV[5])
            local expected_epoch = ARGV[6]
            local new_epoch = ARGV[7]
            local drain_ms = tonumber(ARGV[8])
            local local_active = tonumber(ARGV[9])

            local cur_epoch = redis.call('GET', epochKey)
            if not cur_epoch then
                redis.call('SET', epochKey, new_epoch)
                local until_ms = now_ms + drain_ms
                redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                return '-2:' .. new_epoch
            end

            if expected_epoch ~= '' and cur_epoch ~= expected_epoch and local_active > 0 then
                local until_ms = now_ms + drain_ms
                local cur_drain = tonumber(redis.call('GET', drainKey) or '0')
                if until_ms > cur_drain then
                    redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                end
                return '-1:' .. cur_epoch
            end

            local drain_until = tonumber(redis.call('GET', drainKey) or '0')
            if drain_until > now_ms then
                return '-1:' .. cur_epoch
            end

            redis.call('ZREMRANGEBYSCORE', slotKey, '-inf', now_ms)
            local current = redis.call('ZCARD', slotKey)
            if current >= max_limit then
                return '0:' .. cur_epoch
            end
            redis.call('ZADD', slotKey, expire_ms, token)
            redis.call('EXPIRE', slotKey, key_ttl_sec)
            return '1:' .. cur_epoch
            """;

    /**
     * Same-slot Datasource sub-budget admission (acquired after Physical Endpoint epoch+drain+slot gate succeeds).
     */
    private static final String ACQUIRE_DS_LUA = """
            local slotKey = KEYS[1]
            local drainKey = KEYS[2]
            local now_ms = tonumber(ARGV[1])
            local expire_ms = tonumber(ARGV[2])
            local max_limit = tonumber(ARGV[3])
            local token = ARGV[4]
            local key_ttl_sec = tonumber(ARGV[5])

            local drain_until = tonumber(redis.call('GET', drainKey) or '0')
            if drain_until > now_ms then
                return -1
            end

            redis.call('ZREMRANGEBYSCORE', slotKey, '-inf', now_ms)
            local current = redis.call('ZCARD', slotKey)
            if current >= max_limit then
                return 0
            end
            redis.call('ZADD', slotKey, expire_ms, token)
            redis.call('EXPIRE', slotKey, key_ttl_sec)
            return 1
            """;

    private static final String SET_SHARED_DRAIN_LUA = """
            local drainKey = KEYS[1]
            local new_until = tonumber(ARGV[1])
            local ttl_ms = tonumber(ARGV[2])
            local cur = tonumber(redis.call('GET', drainKey) or '0')
            if new_until > cur then
                redis.call('SET', drainKey, tostring(new_until), 'PX', ttl_ms)
                return new_until
            end
            return cur
            """;

    /**
     * Renews lease TTL while atomically verifying BOTH slot membership AND recovery epoch continuity.
     * Returns 1 if renewed, 0 if slot or epoch disappeared/changed (triggers immediate shared drain).
     */
    private static final String RENEW_PE_LUA = """
            local slotKey = KEYS[1]
            local epochKey = KEYS[2]
            local new_expire_ms = tonumber(ARGV[1])
            local token = ARGV[2]
            local key_ttl_sec = tonumber(ARGV[3])
            local expected_epoch = ARGV[4]

            local cur_epoch = redis.call('GET', epochKey)
            if not cur_epoch or cur_epoch ~= expected_epoch then
                return 0
            end
            local score = redis.call('ZSCORE', slotKey, token)
            if not score then
                return 0
            end
            redis.call('ZADD', slotKey, new_expire_ms, token)
            redis.call('EXPIRE', slotKey, key_ttl_sec)
            return 1
            """;

    private static final String RENEW_DS_LUA = """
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
    private final DefaultRedisScript<String> acquirePeScript;
    private final DefaultRedisScript<Long> acquireDsScript;
    private final DefaultRedisScript<Long> setSharedDrainScript;
    private final DefaultRedisScript<Long> renewPeScript;
    private final DefaultRedisScript<Long> renewDsScript;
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
    private final ConcurrentHashMap<Long, Long> maxExecMsByEndpoint = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> observedEpochByEndpoint = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> localDrainUntilByEndpoint = new ConcurrentHashMap<>();
    private final AtomicBoolean simulatedRedisOutage = new AtomicBoolean(false);
    private final long defaultLeaseTtlMs;

    public PhysicalConcurrencyLeaseManager(StringRedisTemplate redisTemplate, long defaultLeaseTtlMs) {
        this.redisTemplate = redisTemplate;
        this.defaultLeaseTtlMs = Math.max(1500L, defaultLeaseTtlMs);
        this.acquirePeScript = new DefaultRedisScript<>(ACQUIRE_PE_LUA, String.class);
        this.acquireDsScript = new DefaultRedisScript<>(ACQUIRE_DS_LUA, Long.class);
        this.setSharedDrainScript = new DefaultRedisScript<>(SET_SHARED_DRAIN_LUA, Long.class);
        this.renewPeScript = new DefaultRedisScript<>(RENEW_PE_LUA, Long.class);
        this.renewDsScript = new DefaultRedisScript<>(RENEW_DS_LUA, Long.class);
        this.releaseScript = new DefaultRedisScript<>(RELEASE_LUA, Long.class);

        // Background probe for endpoints with active local workers: if Redis epoch disappeared/changed, arm shared drain
        this.watchdogExecutor.scheduleAtFixedRate(this::probeActiveEndpointsContinuity, 1000L, 1000L, TimeUnit.MILLISECONDS);
    }

    /**
     * Seeds a brand-new Physical Endpoint epoch (ONLY when the endpoint was just created and has never served queries).
     * Never clears an active drain gate.
     */
    public void seedFreshEndpointEpochIfAbsent(Long physicalEndpointId) {
        if (physicalEndpointId == null || simulatedRedisOutage.get()) {
            return;
        }
        try {
            String candidate = "ep-" + UUID.randomUUID();
            Boolean created = redisTemplate.opsForValue().setIfAbsent(physicalEpochKey(physicalEndpointId), candidate);
            if (Boolean.TRUE.equals(created)) {
                observedEpochByEndpoint.put(physicalEndpointId, candidate);
            } else {
                String existing = redisTemplate.opsForValue().get(physicalEpochKey(physicalEndpointId));
                if (existing != null) {
                    observedEpochByEndpoint.put(physicalEndpointId, existing);
                }
            }
        } catch (Exception e) {
            log.debug("Failed to seed fresh endpoint epoch for peId={}: {}", physicalEndpointId, e.getMessage());
        }
    }

    /** Fault-injection hook for tests */
    public void setSimulatedRedisOutage(boolean down) {
        boolean wasDown = simulatedRedisOutage.getAndSet(down);
        if (wasDown && !down) {
            activeWorkersByEndpoint.forEach((peId, count) -> {
                if (count.get() > 0) {
                    long maxExec = maxExecMsByEndpoint.getOrDefault(peId, 30_000L);
                    publishSharedDrainQuarantine(peId, maxExec);
                }
            });
        }
    }

    /**
     * Background safety net: verifies every endpoint with live local workers still matches its Redis epoch.
     */
    public void probeActiveEndpointsContinuity() {
        if (simulatedRedisOutage.get()) return;
        activeWorkersByEndpoint.forEach((peId, count) -> {
            if (count.get() <= 0) return;
            try {
                String expected = observedEpochByEndpoint.get(peId);
                String current = redisTemplate.opsForValue().get(physicalEpochKey(peId));
                if (current == null || (expected != null && !expected.equals(current))) {
                    long maxExec = maxExecMsByEndpoint.getOrDefault(peId, 30_000L);
                    if (current == null) {
                        String newEpoch = "ep-" + UUID.randomUUID();
                        redisTemplate.opsForValue().setIfAbsent(physicalEpochKey(peId), newEpoch);
                    }
                    publishSharedDrainQuarantine(peId, maxExec);
                    log.warn("Redis epoch discontinuity detected for active peId={} (expected={} current={}); armed shared drain for {}ms",
                            peId, expected, current, maxExec);
                }
            } catch (Exception e) {
                log.debug("Redis continuity probe failed for peId={}: {}", peId, e.getMessage());
            }
        });
    }

    public void publishSharedDrainQuarantine(Long physicalEndpointId, long durationMs) {
        long safeDuration = Math.max(1000L, durationMs);
        long untilMs = System.currentTimeMillis() + safeDuration;
        localDrainUntilByEndpoint.merge(physicalEndpointId, untilMs, Math::max);
        if (!simulatedRedisOutage.get()) {
            try {
                redisTemplate.execute(
                        setSharedDrainScript,
                        List.of(physicalDrainKey(physicalEndpointId)),
                        String.valueOf(untilMs),
                        String.valueOf(safeDuration));
            } catch (Exception e) {
                log.warn("Failed to write shared Redis drain key for peId={}: {}", physicalEndpointId, e.getMessage());
            }
        }
    }

    public void clearSharedDrainIfDrained(Long physicalEndpointId) {
        localDrainUntilByEndpoint.remove(physicalEndpointId);
        if (!simulatedRedisOutage.get()) {
            try {
                redisTemplate.delete(physicalDrainKey(physicalEndpointId));
            } catch (Exception ignored) {
            }
        }
    }

    public int getActiveWorkerCount(Long physicalEndpointId) {
        AtomicInteger c = activeWorkersByEndpoint.get(physicalEndpointId);
        return c != null ? c.get() : 0;
    }

    public long getCurrentRedisLeaseCount(Long physicalEndpointId) {
        if (simulatedRedisOutage.get()) return -1;
        String key = physicalKey(physicalEndpointId);
        redisTemplate.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, System.currentTimeMillis());
        Long size = redisTemplate.opsForZSet().zCard(key);
        return size != null ? size : 0L;
    }

    public <T> T executeBounded(Long physicalEndpointId,
                                int physicalHardCap,
                                Long datasourceId,
                                int datasourceBudgetCap,
                                long callerTimeoutMs,
                                long maxOriginExecutionMs,
                                Supplier<T> originWork,
                                Runnable onTimeoutCancel) {
        return executeBounded(physicalEndpointId, physicalHardCap, datasourceId, datasourceBudgetCap,
                callerTimeoutMs, maxOriginExecutionMs, originWork, onTimeoutCancel, () -> true);
    }

    /**
     * Executes an origin query under strict Physical Endpoint & Datasource concurrency leases:
     * - Atomic Lua checks recovery epoch + shared drain gate + hard concurrency cap in one round-trip.
     * - Watchdog renews TTL and verifies epoch/slot integrity continuously.
     * - On caller timeout OR abnormal worker exit (e.g. JDBC disconnect), worker synchronously executes
     *   confirmOriginTerminated BEFORE releasing the slot; unconfirmed termination keeps slot & arms shared drain!
     */
    public <T> T executeBounded(Long physicalEndpointId,
                                int physicalHardCap,
                                Long datasourceId,
                                int datasourceBudgetCap,
                                long callerTimeoutMs,
                                long maxOriginExecutionMs,
                                Supplier<T> originWork,
                                Runnable onTimeoutCancel,
                                BooleanSupplier confirmOriginTerminated) {
        long safeMaxOriginMs = Math.max(1000L, maxOriginExecutionMs);
        maxExecMsByEndpoint.put(physicalEndpointId, safeMaxOriginMs);
        checkLocalDrainQuarantine(physicalEndpointId);

        if (simulatedRedisOutage.get()) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable; rejecting new origin query to protect physical concurrency hard ceiling");
        }

        String token = "lease-" + UUID.randomUUID();
        String peSlotKey = physicalKey(physicalEndpointId);
        String peDrainKey = physicalDrainKey(physicalEndpointId);
        String peEpochKey = physicalEpochKey(physicalEndpointId);
        String dsSlotKey = datasourceKey(datasourceId);
        String dsDrainKey = datasourceDrainKey(datasourceId);

        // 1. Atomic Physical Endpoint admission (epoch continuity + shared drain + hard cap in ONE Lua execution!)
        String acquiredEpoch = acquirePhysicalLeaseOrThrow(
                physicalEndpointId, peSlotKey, peDrainKey, peEpochKey, physicalHardCap, token, safeMaxOriginMs);

        boolean dsAcquired = false;
        try {
            int effectiveDsCap = Math.min(physicalHardCap, Math.max(1, datasourceBudgetCap));
            acquireDatasourceLeaseOrThrow(dsSlotKey, dsDrainKey, effectiveDsCap, token, "Datasource " + datasourceId);
            dsAcquired = true;
        } catch (RuntimeException e) {
            releaseSilently(peSlotKey, token);
            throw e;
        }

        // 2. Watchdog renews lease TTL & checks epoch continuity while worker is alive
        long renewPeriodMs = Math.max(300L, defaultLeaseTtlMs / 3L);
        ScheduledFuture<?> watchdog = watchdogExecutor.scheduleAtFixedRate(() -> {
            if (simulatedRedisOutage.get()) return;
            try {
                long newExp = System.currentTimeMillis() + defaultLeaseTtlMs;
                long keyTtlSec = Math.max(10L, (defaultLeaseTtlMs / 1000L) * 2);
                Long peRenewed = redisTemplate.execute(renewPeScript,
                        List.of(peSlotKey, peEpochKey),
                        String.valueOf(newExp), token, String.valueOf(keyTtlSec), acquiredEpoch);
                Long dsRenewed = redisTemplate.execute(renewDsScript,
                        List.of(dsSlotKey),
                        String.valueOf(newExp), token, String.valueOf(keyTtlSec));
                if (Long.valueOf(0L).equals(peRenewed) || Long.valueOf(0L).equals(dsRenewed)) {
                    log.warn("Lease token={} or epoch disappeared from Redis while worker is active on peId={}; arming shared drain",
                            token, physicalEndpointId);
                    publishSharedDrainQuarantine(physicalEndpointId, safeMaxOriginMs);
                }
            } catch (Exception ex) {
                log.debug("Lease watchdog renewal failed for token={}: {}", token, ex.getMessage());
            }
        }, renewPeriodMs, renewPeriodMs, TimeUnit.MILLISECONDS);

        AtomicInteger activeCounter = activeWorkersByEndpoint.computeIfAbsent(physicalEndpointId, k -> new AtomicInteger(0));
        activeCounter.incrementAndGet();
        AtomicBoolean callerTimedOut = new AtomicBoolean(false);

        final boolean releaseDs = dsAcquired;
        Future<T> future = queryWorkers.submit(() -> {
            boolean normalCompletion = false;
            try {
                T result = originWork.get();
                normalCompletion = true;
                return result;
            } finally {
                // Confirm real origin termination whenever caller timed out OR worker exited abnormally (e.g. disconnect)!
                boolean confirmed = true;
                if (callerTimedOut.get() || !normalCompletion) {
                    try {
                        confirmed = confirmOriginTerminated == null || confirmOriginTerminated.getAsBoolean();
                    } catch (Exception ex) {
                        confirmed = false;
                    }
                    if (!confirmed) {
                        log.warn("Origin termination UNCONFIRMED for peId={} token={}; retaining lease & arming shared drain for {}ms",
                                physicalEndpointId, token, safeMaxOriginMs);
                        publishSharedDrainQuarantine(physicalEndpointId, safeMaxOriginMs);
                    }
                }
                watchdog.cancel(false);
                int remaining = activeCounter.decrementAndGet();
                if (confirmed) {
                    releaseSilently(peSlotKey, token);
                    if (releaseDs) {
                        releaseSilently(dsSlotKey, token);
                    }
                }
                if (remaining == 0 && confirmed) {
                    localDrainUntilByEndpoint.remove(physicalEndpointId);
                }
            }
        });

        try {
            return future.get(callerTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            callerTimedOut.set(true);
            future.cancel(true);
            if (onTimeoutCancel != null) {
                try {
                    onTimeoutCancel.run();
                } catch (Exception ex) {
                    log.warn("Origin cancel hook failed for peId={}; arming shared drain quarantine", physicalEndpointId, ex);
                    publishSharedDrainQuarantine(physicalEndpointId, safeMaxOriginMs);
                }
            }
            throw new BusinessException(ErrorCode.QUERY_TIMEOUT,
                    "Origin query timed out after " + callerTimeoutMs + "ms (lease retained until origin termination confirmed)", te);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Origin query execution failed", cause);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            callerTimedOut.set(true);
            future.cancel(true);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Interrupted while waiting for origin query", ie);
        }
    }

    private void checkLocalDrainQuarantine(Long physicalEndpointId) {
        Long drainUntil = localDrainUntilByEndpoint.get(physicalEndpointId);
        if (drainUntil == null) return;
        long now = System.currentTimeMillis();
        if (getActiveWorkerCount(physicalEndpointId) == 0 || now >= drainUntil) {
            localDrainUntilByEndpoint.remove(physicalEndpointId);
            return;
        }
        throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                "Physical endpoint " + physicalEndpointId + " is draining in-flight queries after recovery");
    }

    private String acquirePhysicalLeaseOrThrow(Long physicalEndpointId,
                                               String slotKey,
                                               String drainKey,
                                               String epochKey,
                                               int maxLimit,
                                               String token,
                                               long drainDurationMs) {
        try {
            long now = System.currentTimeMillis();
            long expireAt = now + defaultLeaseTtlMs;
            long keyTtlSec = Math.max(10L, (defaultLeaseTtlMs / 1000L) * 2);
            String expectedEpoch = observedEpochByEndpoint.getOrDefault(physicalEndpointId, "");
            String candidateEpoch = "ep-" + UUID.randomUUID();
            int localActive = getActiveWorkerCount(physicalEndpointId);

            String raw = redisTemplate.execute(
                    acquirePeScript,
                    List.of(slotKey, drainKey, epochKey),
                    String.valueOf(now),
                    String.valueOf(expireAt),
                    String.valueOf(Math.max(1, maxLimit)),
                    token,
                    String.valueOf(keyTtlSec),
                    expectedEpoch,
                    candidateEpoch,
                    String.valueOf(drainDurationMs),
                    String.valueOf(localActive));
            if (raw == null || !raw.contains(":")) {
                throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                        "Empty Redis lease result for PhysicalEndpoint " + physicalEndpointId);
            }
            int sep = raw.indexOf(':');
            long code = Long.parseLong(raw.substring(0, sep));
            String currentEpoch = raw.substring(sep + 1);
            if (!currentEpoch.isEmpty()) {
                observedEpochByEndpoint.put(physicalEndpointId, currentEpoch);
            }
            if (code == -2L) {
                log.warn("PhysicalEndpoint {} had missing Redis epoch (restart/flush or cold-start on fresh Redis); armed atomic shared drain for {}ms (epoch={})",
                        physicalEndpointId, drainDurationMs, currentEpoch);
                throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                        "PhysicalEndpoint " + physicalEndpointId + " entered atomic recovery drain quarantine (missing Redis epoch)");
            }
            if (code == -1L) {
                throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                        "PhysicalEndpoint " + physicalEndpointId + " is in shared cluster-wide drain quarantine");
            }
            if (code == 0L) {
                throw new BusinessException(ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED,
                        "Concurrency budget exhausted for PhysicalEndpoint " + physicalEndpointId + " (limit=" + maxLimit + ")");
            }
            return currentEpoch;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable while acquiring concurrency lease for PhysicalEndpoint " + physicalEndpointId, e);
        }
    }

    private void acquireDatasourceLeaseOrThrow(String slotKey, String drainKey, int maxLimit, String token, String label) {
        try {
            long now = System.currentTimeMillis();
            long expireAt = now + defaultLeaseTtlMs;
            long keyTtlSec = Math.max(10L, (defaultLeaseTtlMs / 1000L) * 2);
            Long res = redisTemplate.execute(
                    acquireDsScript,
                    List.of(slotKey, drainKey),
                    String.valueOf(now),
                    String.valueOf(expireAt),
                    String.valueOf(Math.max(1, maxLimit)),
                    token,
                    String.valueOf(keyTtlSec));
            if (res == null) {
                throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE, "Empty Redis lease result for " + label);
            }
            if (res == -1L) {
                throw new BusinessException(ErrorCode.ENDPOINT_DRAINING, label + " is in shared drain quarantine");
            }
            if (res == 0L) {
                throw new BusinessException(ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED,
                        "Concurrency budget exhausted for " + label + " (limit=" + maxLimit + ")");
            }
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
        return "conc:{pe:" + physicalEndpointId + "}:slots";
    }

    public static String physicalDrainKey(Long physicalEndpointId) {
        return "conc:{pe:" + physicalEndpointId + "}:drain";
    }

    public static String physicalEpochKey(Long physicalEndpointId) {
        return "conc:{pe:" + physicalEndpointId + "}:epoch";
    }

    public static String datasourceKey(Long datasourceId) {
        return "conc:{ds:" + datasourceId + "}:slots";
    }

    public static String datasourceDrainKey(Long datasourceId) {
        return "conc:{ds:" + datasourceId + "}:drain";
    }

    @Override
    public void close() {
        watchdogExecutor.shutdownNow();
        queryWorkers.shutdownNow();
    }
}
