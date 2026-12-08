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
import java.util.function.Function;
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
 * 4) Once origin work starts, the worker confirms origin termination after a caller timeout or
 *    abnormal worker exit before releasing the lease.
 * 5) The Lua scripts identify the Redis master serving the endpoint's hash slot. A master change
 *    rotates the epoch and arms drain. The origin worker revalidates its lease after Datasource admission.
 */
@Slf4j
public class PhysicalConcurrencyLeaseManager implements Closeable {

    private static final String REDIS_MASTER_LUA = """
            local function current_master()
                local info = redis.call('INFO', 'server', 'replication')
                local run_id = info:match('run_id:(%x+)')
                local repl_id = info:match('master_replid:(%x+)')
                if not run_id or not repl_id or info:match('role:(%w+)') ~= 'master' then
                    error('Redis master identity is unavailable')
                end
                return run_id .. ':' .. repl_id
            end
            """;

    /**
     * Same-slot atomic admission for Physical Endpoint:
     * KEYS[1] = conc:{pe:id}:slots
     * KEYS[2] = conc:{pe:id}:drain
     * KEYS[3] = conc:{pe:id}:epoch
     * KEYS[4] = conc:{pe:id}:topology
     * ARGV[1] = now_ms
     * ARGV[2] = expire_ms
     * ARGV[3] = max_limit
     * ARGV[4] = token
     * ARGV[5] = key_ttl_sec
     * ARGV[6] = expected_epoch (empty string if cold-start)
     * ARGV[7] = new_epoch (generated candidate epoch if missing)
     * ARGV[8] = drain_ms (provable maxOriginExecutionMs ceiling)
     * ARGV[9] = local_active_workers
     * ARGV[10] = required epoch for dispatch validation (empty string when acquiring)
     *
     * Returns string "<code>:<epoch>":
     *   1  = acquired or revalidated
     *   0  = concurrency budget exhausted
     *  -1  = shared drain quarantine active
     *  -2  = Redis epoch missing (restart/flush or cold-start on fresh Redis) -> armed shared drain atomically
     *  -3  = Expired or missing lease -> armed shared drain atomically
     *  -4  = Redis master topology changed -> rotated epoch and armed shared drain atomically
     */
    private static final String ACQUIRE_PE_LUA = REDIS_MASTER_LUA + """
            local slotKey = KEYS[1]
            local drainKey = KEYS[2]
            local epochKey = KEYS[3]
            local topologyKey = KEYS[4]
            local now_ms = tonumber(ARGV[1])
            local expire_ms = tonumber(ARGV[2])
            local max_limit = tonumber(ARGV[3])
            local token = ARGV[4]
            local key_ttl_sec = tonumber(ARGV[5])
            local expected_epoch = ARGV[6]
            local new_epoch = ARGV[7]
            local drain_ms = tonumber(ARGV[8])
            local local_active = tonumber(ARGV[9])
            local required_epoch = ARGV[10]
            local current_topology = current_master()

            local cur_topology = redis.call('GET', topologyKey)

            local cur_epoch = redis.call('GET', epochKey)
            if not cur_epoch then
                redis.call('SET', epochKey, new_epoch)
                redis.call('SET', topologyKey, current_topology)
                local until_ms = now_ms + drain_ms
                redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                return '-2:' .. new_epoch
            end

            if cur_topology ~= current_topology then
                redis.call('SET', epochKey, new_epoch)
                redis.call('SET', topologyKey, current_topology)
                local until_ms = now_ms + drain_ms
                local cur_drain = tonumber(redis.call('GET', drainKey) or '0')
                if until_ms > cur_drain then
                    redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                end
                return '-4:' .. new_epoch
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

            if required_epoch ~= '' then
                if cur_epoch ~= required_epoch then
                    return '-1:' .. cur_epoch
                end
                local score = redis.call('ZSCORE', slotKey, token)
                if not score or tonumber(score) <= now_ms then
                    redis.call('SET', drainKey, tostring(now_ms + drain_ms), 'PX', drain_ms)
                    return '-3:' .. cur_epoch
                end
                return '1:' .. cur_epoch
            end

            local expired_removed = redis.call('ZREMRANGEBYSCORE', slotKey, '-inf', now_ms)
            if expired_removed > 0 then
                local until_ms = now_ms + drain_ms
                local cur_drain = tonumber(redis.call('GET', drainKey) or '0')
                if until_ms > cur_drain then
                    redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                end
                return '-3:' .. cur_epoch
            end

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
            local drain_ms = tonumber(ARGV[6])

            local drain_until = tonumber(redis.call('GET', drainKey) or '0')
            if drain_until > now_ms then
                return -1
            end

            local expired_removed = redis.call('ZREMRANGEBYSCORE', slotKey, '-inf', now_ms)
            if expired_removed > 0 then
                local until_ms = now_ms + drain_ms
                local cur_drain = tonumber(redis.call('GET', drainKey) or '0')
                if until_ms > cur_drain then
                    redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
                end
                return -1
            end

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

    private static final String SEED_PE_LUA = REDIS_MASTER_LUA + """
            local epoch = redis.call('GET', KEYS[1])
            if epoch then return epoch end
            if redis.call('EXISTS', KEYS[2]) == 1 then return false end
            local master = current_master()
            redis.call('SET', KEYS[1], ARGV[1])
            redis.call('SET', KEYS[2], master)
            return ARGV[1]
            """;

    private static final String RECOVER_PE_LUA = REDIS_MASTER_LUA + """
            local drainKey = KEYS[1]
            local epochKey = KEYS[2]
            local topologyKey = KEYS[3]
            local expected_epoch = ARGV[1]
            local new_epoch = ARGV[2]
            local now_ms = tonumber(ARGV[3])
            local drain_ms = tonumber(ARGV[4])
            local current_topology = current_master()

            local cur_epoch = redis.call('GET', epochKey)
            local cur_topology = redis.call('GET', topologyKey)
            local topology_changed = cur_topology ~= current_topology
            if cur_epoch and (expected_epoch == '' or cur_epoch == expected_epoch) and not topology_changed then
                return '0:' .. cur_epoch
            end
            if not cur_epoch or topology_changed then
                redis.call('SET', epochKey, new_epoch)
                cur_epoch = new_epoch
            end
            redis.call('SET', topologyKey, current_topology)
            local until_ms = now_ms + drain_ms
            local cur_drain = tonumber(redis.call('GET', drainKey) or '0')
            if until_ms > cur_drain then
                redis.call('SET', drainKey, tostring(until_ms), 'PX', drain_ms)
            end
            return '1:' .. cur_epoch
            """;

    /**
     * Renews lease TTL while atomically verifying BOTH slot membership AND recovery epoch continuity.
     * Returns 1 if renewed, 0 if slot or epoch disappeared/changed (triggers immediate shared drain).
     */
    private static final String RENEW_PE_LUA = REDIS_MASTER_LUA + """
            local slotKey = KEYS[1]
            local epochKey = KEYS[2]
            local topologyKey = KEYS[3]
            local now_ms = tonumber(ARGV[1])
            local new_expire_ms = tonumber(ARGV[2])
            local token = ARGV[3]
            local key_ttl_sec = tonumber(ARGV[4])
            local expected_epoch = ARGV[5]

            local cur_epoch = redis.call('GET', epochKey)
            if cur_epoch ~= expected_epoch or redis.call('GET', topologyKey) ~= current_master() then
                return 0
            end
            local score = redis.call('ZSCORE', slotKey, token)
            if not score or tonumber(score) <= now_ms then
                return 0
            end
            redis.call('ZADD', slotKey, new_expire_ms, token)
            redis.call('EXPIRE', slotKey, key_ttl_sec)
            return 1
            """;

    private static final String RENEW_DS_LUA = """
            local key = KEYS[1]
            local now_ms = tonumber(ARGV[1])
            local new_expire_ms = tonumber(ARGV[2])
            local token = ARGV[3]
            local key_ttl_sec = tonumber(ARGV[4])

            local score = redis.call('ZSCORE', key, token)
            if not score or tonumber(score) <= now_ms then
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
    private final DefaultRedisScript<String> seedPeScript;
    private final DefaultRedisScript<String> recoverPeScript;
    private final DefaultRedisScript<Long> renewPeScript;
    private final DefaultRedisScript<Long> renewDsScript;
    private final DefaultRedisScript<Long> releaseScript;

    private final ExecutorService queryWorkers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "origin-query-worker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService cancelExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "origin-query-cancel");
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
        this.seedPeScript = new DefaultRedisScript<>(SEED_PE_LUA, String.class);
        this.recoverPeScript = new DefaultRedisScript<>(RECOVER_PE_LUA, String.class);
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
            String epoch = redisTemplate.execute(seedPeScript,
                    List.of(physicalEpochKey(physicalEndpointId), physicalTopologyKey(physicalEndpointId)),
                    "ep-" + UUID.randomUUID());
            if (epoch != null) {
                observedEpochByEndpoint.put(physicalEndpointId, epoch);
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
                long maxExec = maxExecMsByEndpoint.getOrDefault(peId, 30_000L);
                long safeDuration = Math.max(1000L, maxExec);
                long nowMs = System.currentTimeMillis();
                long untilMs = nowMs + safeDuration;
                String raw = redisTemplate.execute(
                        recoverPeScript,
                        List.of(physicalDrainKey(peId), physicalEpochKey(peId), physicalTopologyKey(peId)),
                        expected != null ? expected : "",
                        "ep-" + UUID.randomUUID(),
                        String.valueOf(nowMs),
                        String.valueOf(safeDuration));
                if (raw == null || !raw.contains(":")) return;
                int separator = raw.indexOf(':');
                String current = raw.substring(separator + 1);
                observedEpochByEndpoint.put(peId, current);
                if ("1".equals(raw.substring(0, separator))) {
                    localDrainUntilByEndpoint.merge(peId, untilMs, Math::max);
                    log.warn("Redis epoch discontinuity detected for active peId={} (expected={} current={}); armed atomic shared drain for {}ms",
                            peId, expected, current, safeDuration);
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
        // Read-only count: NEVER evict expired slots here so ACQUIRE_PE_LUA can detect renewal stalls atomically!
        Long size = redisTemplate.opsForZSet().count(key, System.currentTimeMillis() + 1.0, Double.POSITIVE_INFINITY);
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

    public <T> T executeBounded(Long physicalEndpointId,
                                int physicalHardCap,
                                Long datasourceId,
                                int datasourceBudgetCap,
                                long callerTimeoutMs,
                                long maxOriginExecutionMs,
                                Supplier<T> originWork,
                                Runnable onTimeoutCancel,
                                BooleanSupplier confirmOriginTerminated) {
        return executeBounded(physicalEndpointId, physicalHardCap, datasourceId, datasourceBudgetCap,
                callerTimeoutMs, maxOriginExecutionMs, beforeDispatch -> {
                    beforeDispatch.run();
                    return originWork.get();
                }, onTimeoutCancel, confirmOriginTerminated);
    }

    /** Runs under both leases. The origin executor must run the supplied check immediately before dispatch. */
    public <T> T executeBounded(Long physicalEndpointId,
                                int physicalHardCap,
                                Long datasourceId,
                                int datasourceBudgetCap,
                                long callerTimeoutMs,
                                long maxOriginExecutionMs,
                                Function<Runnable, T> originWork,
                                Runnable onTimeoutCancel,
                                BooleanSupplier confirmOriginTerminated) {
        long safeMaxOriginMs = Math.max(1000L, maxOriginExecutionMs);
        // A shorter request must not shrink the drain window of a longer in-flight query.
        maxExecMsByEndpoint.merge(physicalEndpointId, safeMaxOriginMs, Math::max);
        // Admission and the pre-dispatch revalidation must arm the drain gate for the longest query this
        // node has admitted for the endpoint, not just for the current (possibly shorter) request.
        long drainDurationMs = Math.max(safeMaxOriginMs,
                maxExecMsByEndpoint.getOrDefault(physicalEndpointId, safeMaxOriginMs));
        checkLocalDrainQuarantine(physicalEndpointId);

        if (simulatedRedisOutage.get()) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable; rejecting new origin query to protect physical concurrency hard ceiling");
        }

        String token = "lease-" + UUID.randomUUID();
        String peSlotKey = physicalKey(physicalEndpointId);
        String peEpochKey = physicalEpochKey(physicalEndpointId);
        String peTopologyKey = physicalTopologyKey(physicalEndpointId);
        String dsSlotKey = datasourceKey(datasourceId);
        String dsDrainKey = datasourceDrainKey(datasourceId);

        // 1. Atomic Physical Endpoint admission (epoch continuity + shared drain + hard cap in ONE Lua execution!)
        String acquiredEpoch = requirePhysicalLease(physicalEndpointId, physicalHardCap, token, drainDurationMs, "");

        try {
            int effectiveDsCap = Math.min(physicalHardCap, Math.max(1, datasourceBudgetCap));
            acquireDatasourceLeaseOrThrow(dsSlotKey, dsDrainKey, effectiveDsCap, token, drainDurationMs, "Datasource " + datasourceId);
        } catch (RuntimeException e) {
            releaseSilently(peSlotKey, token);
            throw e;
        }

        // 2. Watchdog renews lease TTL & checks epoch + expiration continuity while worker is alive
        long renewPeriodMs = Math.max(300L, defaultLeaseTtlMs / 3L);
        ScheduledFuture<?> watchdog = watchdogExecutor.scheduleAtFixedRate(() -> {
            if (simulatedRedisOutage.get()) return;
            try {
                long nowMs = System.currentTimeMillis();
                long newExp = nowMs + defaultLeaseTtlMs;
                long keyTtlSec = Math.max(86400L, (drainDurationMs / 1000L) * 4 + 60L);
                Long peRenewed = redisTemplate.execute(renewPeScript,
                        List.of(peSlotKey, peEpochKey, peTopologyKey),
                        String.valueOf(nowMs), String.valueOf(newExp), token, String.valueOf(keyTtlSec), acquiredEpoch);
                Long dsRenewed = redisTemplate.execute(renewDsScript,
                        List.of(dsSlotKey),
                        String.valueOf(nowMs), String.valueOf(newExp), token, String.valueOf(keyTtlSec));
                if (Long.valueOf(0L).equals(peRenewed) || Long.valueOf(0L).equals(dsRenewed)) {
                    log.warn("Lease token={} expired or epoch disappeared in Redis while worker is active on peId={}; arming shared drain",
                            token, physicalEndpointId);
                    publishSharedDrainQuarantine(physicalEndpointId, drainDurationMs);
                }
            } catch (Exception ex) {
                log.debug("Lease watchdog renewal failed for token={}: {}", token, ex.getMessage());
            }
        }, renewPeriodMs, renewPeriodMs, TimeUnit.MILLISECONDS);

        AtomicInteger activeCounter = activeWorkersByEndpoint.computeIfAbsent(physicalEndpointId, k -> new AtomicInteger(0));
        activeCounter.incrementAndGet();
        AtomicBoolean callerTimedOut = new AtomicBoolean(false);

        Future<T> future = queryWorkers.submit(() -> {
            AtomicBoolean originStarted = new AtomicBoolean(false);
            boolean normalCompletion = false;
            try {
                T result = originWork.apply(() -> {
                    requirePhysicalLease(physicalEndpointId, physicalHardCap, token, drainDurationMs, acquiredEpoch);
                    if (callerTimedOut.get() || Thread.currentThread().isInterrupted()) {
                        throw new BusinessException(ErrorCode.QUERY_TIMEOUT, "Caller stopped waiting before origin dispatch");
                    }
                    originStarted.set(true);
                });
                normalCompletion = true;
                return result;
            } finally {
                boolean confirmed = true;
                if (originStarted.get() && (callerTimedOut.get() || !normalCompletion)) {
                    try {
                        confirmed = confirmOriginTerminated == null || confirmOriginTerminated.getAsBoolean();
                    } catch (Exception ex) {
                        confirmed = false;
                    }
                    if (!confirmed) {
                        log.warn("Origin termination UNCONFIRMED for peId={} token={}; retaining lease & arming shared drain for {}ms",
                                physicalEndpointId, token, drainDurationMs);
                        publishSharedDrainQuarantine(physicalEndpointId, drainDurationMs);
                    }
                }
                watchdog.cancel(false);
                int remaining = activeCounter.decrementAndGet();
                if (confirmed) {
                    releaseSilently(peSlotKey, token);
                    releaseSilently(dsSlotKey, token);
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
                // Dispatch origin cancel off the HTTP caller thread so 504 returns promptly without waiting on DB/network!
                // Worker's finally block still synchronously confirms origin termination BEFORE releasing the lease.
                cancelExecutor.submit(() -> {
                    try {
                        onTimeoutCancel.run();
                    } catch (Exception ex) {
                        log.warn("Origin cancel hook failed for peId={}; arming shared drain quarantine", physicalEndpointId, ex);
                        publishSharedDrainQuarantine(physicalEndpointId, drainDurationMs);
                    }
                });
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

    private String requirePhysicalLease(Long physicalEndpointId, int maxLimit, String token,
                                        long drainDurationMs, String requiredEpoch) {
        try {
            long now = System.currentTimeMillis();
            long expireAt = now + defaultLeaseTtlMs;
            long keyTtlSec = Math.max(86400L, (drainDurationMs / 1000L) * 4 + 60L);
            String expectedEpoch = observedEpochByEndpoint.getOrDefault(physicalEndpointId, "");
            String candidateEpoch = "ep-" + UUID.randomUUID();
            int localActive = getActiveWorkerCount(physicalEndpointId);

            String raw = redisTemplate.execute(
                    acquirePeScript,
                    List.of(physicalKey(physicalEndpointId), physicalDrainKey(physicalEndpointId),
                            physicalEpochKey(physicalEndpointId), physicalTopologyKey(physicalEndpointId)),
                    String.valueOf(now),
                    String.valueOf(expireAt),
                    String.valueOf(Math.max(1, maxLimit)),
                    token,
                    String.valueOf(keyTtlSec),
                    expectedEpoch,
                    candidateEpoch,
                    String.valueOf(drainDurationMs),
                    String.valueOf(localActive),
                    requiredEpoch);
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
            if (code == -4L) {
                log.warn("PhysicalEndpoint {} detected Redis master topology change; rotated epoch and armed atomic shared drain for {}ms",
                        physicalEndpointId, drainDurationMs);
                throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                        "PhysicalEndpoint " + physicalEndpointId + " entered atomic recovery drain quarantine after Redis master failover");
            }
            if (code == -3L) {
                log.warn("PhysicalEndpoint {} detected a missing or expired lease in Redis; armed atomic shared drain for {}ms",
                        physicalEndpointId, drainDurationMs);
                throw new BusinessException(ErrorCode.ENDPOINT_DRAINING,
                        "PhysicalEndpoint " + physicalEndpointId + " entered atomic drain quarantine after a missing or expired lease");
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
            if (code != 1L || currentEpoch.isEmpty()) {
                throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                        "Invalid Redis lease result for PhysicalEndpoint " + physicalEndpointId);
            }
            return currentEpoch;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE,
                    "Redis unavailable while checking concurrency lease for PhysicalEndpoint " + physicalEndpointId, e);
        }
    }

    private void acquireDatasourceLeaseOrThrow(String slotKey, String drainKey, int maxLimit, String token, long drainDurationMs, String label) {
        try {
            long now = System.currentTimeMillis();
            long expireAt = now + defaultLeaseTtlMs;
            long keyTtlSec = Math.max(86400L, (drainDurationMs / 1000L) * 4 + 60L);
            Long res = redisTemplate.execute(
                    acquireDsScript,
                    List.of(slotKey, drainKey),
                    String.valueOf(now),
                    String.valueOf(expireAt),
                    String.valueOf(Math.max(1, maxLimit)),
                    token,
                    String.valueOf(keyTtlSec),
                    String.valueOf(drainDurationMs));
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

    public static String physicalTopologyKey(Long physicalEndpointId) {
        return "conc:{pe:" + physicalEndpointId + "}:topology";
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
        cancelExecutor.shutdownNow();
        queryWorkers.shutdownNow();
    }
}
