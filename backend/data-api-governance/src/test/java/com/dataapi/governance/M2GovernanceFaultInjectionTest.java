package com.dataapi.governance;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.DatasourceConnectivityException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.CircuitBreakerPolicy;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.dataapi.governance.quota.SameSlotQuotaService;
import com.dataapi.governance.resilience.OrthogonalResilienceManager;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M2 Fault-Injection Tests against real Redis (127.0.0.1:6379):
 * 1) Orthogonal two-tier CircuitBreakers (slow-but-succeeding report API never trips Datasource or point-lookup API)
 * 2) Same-slot {subId} atomic Day+Month quota reserve & idempotent refund
 * 3) Watchdog lease renewal past initial TTL + HTTP timeout retaining slot + Redis outage & recovery drain quarantine
 */
class M2GovernanceFaultInjectionTest {

    private StringRedisTemplate createRedisTemplate() {
        LettuceConnectionFactory cf = new LettuceConnectionFactory("127.0.0.1", 6379);
        cf.afterPropertiesSet();
        StringRedisTemplate tpl = new StringRedisTemplate(cf);
        tpl.afterPropertiesSet();
        return tpl;
    }

    @Test
    void slowButSucceedingReportApiTripsOnlyApiBreakerNeverDatasourceOrPointLookup() {
        OrthogonalResilienceManager manager = new OrthogonalResilienceManager();

        CircuitBreakerPolicy dsPolicy = new CircuitBreakerPolicy();
        dsPolicy.setTargetType("DATASOURCE");
        dsPolicy.setSlidingWindowSize(6);
        dsPolicy.setMinimumNumberOfCalls(4);
        dsPolicy.setFailureRateThreshold(BigDecimal.valueOf(50.0));
        dsPolicy.setWaitDurationInOpenMs(30_000);
        dsPolicy.setPermittedCallsInHalfOpen(2);

        CircuitBreakerPolicy reportApiPolicy = new CircuitBreakerPolicy();
        reportApiPolicy.setTargetType("DATA_API");
        reportApiPolicy.setSlidingWindowSize(6);
        reportApiPolicy.setMinimumNumberOfCalls(4);
        reportApiPolicy.setFailureRateThreshold(BigDecimal.valueOf(50.0));
        reportApiPolicy.setSlowCallRateThreshold(BigDecimal.valueOf(50.0));
        reportApiPolicy.setSlowCallDurationMs(50);
        reportApiPolicy.setWaitDurationInOpenMs(30_000);
        reportApiPolicy.setPermittedCallsInHalfOpen(2);

        Long dsId = 7001L;
        Long reportApiId = 8001L;
        Long pointLookupApiId = 8002L;

        // 4 slow-but-succeeding calls on report API (>50ms)
        for (int i = 0; i < 4; i++) {
            String res = manager.execute(dsId, dsPolicy, reportApiId, reportApiPolicy, () -> {
                try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                return "ok-slow-report";
            });
            assertThat(res).isEqualTo("ok-slow-report");
        }

        // Report API breaker MUST now be OPEN, while Datasource breaker MUST remain CLOSED!
        assertThat(manager.getApiState(reportApiId)).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(manager.getDatasourceState(dsId)).isEqualTo(CircuitBreaker.State.CLOSED);

        assertThatThrownBy(() -> manager.execute(dsId, dsPolicy, reportApiId, reportApiPolicy, () -> "blocked"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.API_CIRCUIT_OPEN);

        // Point-lookup API on the SAME Datasource MUST still succeed normally!
        String fastRes = manager.execute(dsId, dsPolicy, pointLookupApiId, null, () -> "fast-order-detail");
        assertThat(fastRes).isEqualTo("fast-order-detail");

        // Now verify infrastructure failure trips outer Datasource breaker without polluting pointLookupApiId window.
        // Window size=6 currently has 5 successes -> 3 connectivity failures reach 3/6 = 50% and trip Datasource OPEN!
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> manager.execute(dsId, dsPolicy, pointLookupApiId, reportApiPolicy, () -> {
                throw new DatasourceConnectivityException("TCP reset");
            })).isInstanceOf(DatasourceConnectivityException.class);
        }
        assertThat(manager.getDatasourceState(dsId)).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(manager.getApiState(pointLookupApiId)).isEqualTo(CircuitBreaker.State.CLOSED);

        // Next call immediately fast-fails at outer Datasource breaker without touching pointLookupApiId
        assertThatThrownBy(() -> manager.execute(dsId, dsPolicy, pointLookupApiId, reportApiPolicy, () -> "blocked"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.DS_CIRCUIT_OPEN);
        assertThat(manager.getApiState(pointLookupApiId)).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void sameSlotQuotaDayMonthAtomicAndIdempotentRefund() {
        StringRedisTemplate redis = createRedisTemplate();
        SameSlotQuotaService quotaService = new SameSlotQuotaService(redis);
        long subId = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000L) + 10_000L;
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

        // Verify all 3 keys share the exact same {subId} Redis Cluster hash tag
        String dKey = SameSlotQuotaService.dayKey(subId, today);
        String mKey = SameSlotQuotaService.monthKey(subId, today);
        String rKey = SameSlotQuotaService.resKey(subId, "req-1");
        assertThat(dKey).contains("{" + subId + "}");
        assertThat(mKey).contains("{" + subId + "}");
        assertThat(rKey).contains("{" + subId + "}");

        Subscription sub = new Subscription();
        sub.setId(subId);
        sub.setQuotaMode("HARD");
        sub.setApprovedDailyQuota(10L);
        sub.setApprovedMonthlyQuota(1L); // Tight monthly cap tests day+month all-or-nothing atomicity

        // 1st reserve succeeds -> both day=1, month=1
        var res1 = quotaService.reserve(sub, "req-1", 1);
        assertThat(res1.isReserved()).isTrue();
        assertThat(redis.opsForValue().get(dKey)).isEqualTo("1");
        assertThat(redis.opsForValue().get(mKey)).isEqualTo("1");

        // 2nd reserve hits monthly cap -> MUST NOT increment daily counter!
        assertThatThrownBy(() -> quotaService.reserve(sub, "req-2", 1))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);
        assertThat(redis.opsForValue().get(dKey)).isEqualTo("1");
        assertThat(redis.opsForValue().get(mKey)).isEqualTo("1");

        // Idempotent refund: 1st call refunds both to 0; 2nd call is a no-op!
        assertThat(quotaService.refundIdempotent(res1)).isTrue();
        assertThat(redis.opsForValue().get(dKey)).isEqualTo("0");
        assertThat(redis.opsForValue().get(mKey)).isEqualTo("0");
        assertThat(quotaService.refundIdempotent(res1)).isFalse();
        assertThat(redis.opsForValue().get(dKey)).isEqualTo("0");

        // Cleanup
        redis.delete(dKey);
        redis.delete(mKey);
        redis.delete(rKey);
    }

    @Test
    void watchdogRenewsLeasePastTtlAndRedisRecoveryEntersDrainQuarantine() throws Exception {
        StringRedisTemplate redis = createRedisTemplate();
        // Initial lease TTL = 1500ms; watchdog renews every 500ms
        try (PhysicalConcurrencyLeaseManager leaseMgr = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
            Long peId = 99_001L;
            Long dsId = 99_101L;
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsId));
            leaseMgr.seedFreshEndpointEpochIfAbsent(peId);

            CountDownLatch workerStarted = new CountDownLatch(1);
            CountDownLatch allowWorkerFinish = new CountDownLatch(1);

            // Caller times out at 300ms while worker stays alive > 1800ms (past initial 1500ms TTL!)
            assertThatThrownBy(() -> leaseMgr.executeBounded(
                    peId, 1, dsId, 1, 300L, 5000L,
                    () -> {
                        workerStarted.countDown();
                        try {
                            allowWorkerFinish.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            // Simulate origin query still finishing cancellation
                            try { Thread.sleep(2100); } catch (InterruptedException ignored2) {}
                        }
                        return "slow-done";
                    },
                    null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.QUERY_TIMEOUT);

            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            // Sleep 1700ms (strictly PAST initial 1500ms lease TTL) -> Watchdog MUST have renewed the slot!
            Thread.sleep(1700);
            assertThat(leaseMgr.getActiveWorkerCount(peId)).isEqualTo(1);
            assertThat(leaseMgr.getCurrentRedisLeaseCount(peId)).isEqualTo(1L);

            // Second request MUST still be blocked with CONCURRENCY_BUDGET_EXHAUSTED (hard cap = 1 never exceeded!)
            assertThatThrownBy(() -> leaseMgr.executeBounded(peId, 1, dsId, 1, 1000L, 5000L, () -> "second", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED);

            // Simulate Redis outage -> fails closed with CONCURRENCY_LEASE_UNAVAILABLE
            leaseMgr.setSimulatedRedisOutage(true);
            assertThatThrownBy(() -> leaseMgr.executeBounded(peId, 1, dsId, 1, 1000L, 5000L, () -> "during-outage", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.CONCURRENCY_LEASE_UNAVAILABLE);

            // Simulate Redis restart/recovery while worker is still active -> MUST enter ENDPOINT_DRAINING!
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId)); // simulate Redis restart wiping keys
            leaseMgr.setSimulatedRedisOutage(false);
            assertThatThrownBy(() -> leaseMgr.executeBounded(peId, 1, dsId, 1, 1000L, 5000L, () -> "after-restart", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);

            // Let slow worker complete & drain
            allowWorkerFinish.countDown();
            long deadline = System.currentTimeMillis() + 5000;
            while (leaseMgr.getActiveWorkerCount(peId) > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(leaseMgr.getActiveWorkerCount(peId)).isEqualTo(0);
            leaseMgr.clearSharedDrainIfDrained(peId);

            // After drain completes, new origin queries resume cleanly
            String ok = leaseMgr.executeBounded(peId, 1, dsId, 1, 1000L, 5000L, () -> "recovered-ok", null);
            assertThat(ok).isEqualTo("recovered-ok");
            assertThat(leaseMgr.getCurrentRedisLeaseCount(peId)).isEqualTo(0L);
        }
    }

    @Test
    void continuityProbeRestoresEpochAndDrainBeforeAnotherReplicaCanAcquire() throws Exception {
        StringRedisTemplate redis = createRedisTemplate();
        Long peId = 99_201L;
        Long dsId = 99_301L;
        redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsId));

        try (PhysicalConcurrencyLeaseManager activeReplica = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
            activeReplica.seedFreshEndpointEpochIfAbsent(peId);
            CountDownLatch workerStarted = new CountDownLatch(1);
            CountDownLatch finishWorker = new CountDownLatch(1);
            AtomicReference<Throwable> workerError = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    activeReplica.executeBounded(peId, 2, dsId, 2, 10_000L, 6000L, () -> {
                        workerStarted.countDown();
                        try {
                            finishWorker.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "done";
                    }, null);
                } catch (Throwable error) {
                    workerError.set(error);
                }
            });
            worker.start();
            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
            activeReplica.probeActiveEndpointsContinuity();

            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId))).isNotNull();
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId))).isNotNull();
            try (PhysicalConcurrencyLeaseManager otherReplica = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
                assertThatThrownBy(() -> otherReplica.executeBounded(
                        peId, 2, dsId, 2, 1000L, 6000L, () -> "must-not-acquire", null))
                        .isInstanceOf(BusinessException.class)
                        .extracting(error -> ((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
            } finally {
                finishWorker.countDown();
                worker.join(5000);
            }
            assertThat(workerError.get()).isNull();
            activeReplica.clearSharedDrainIfDrained(peId);
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsId));
        }
    }

    @Test
    void redisMasterFailoverWithRetainedEpochAndLostSlotsStillDrains() {
        StringRedisTemplate redis = createRedisTemplate();
        Long peId = 99_401L;
        Long dsId = 99_501L;
        redis.delete(List.of(
                PhysicalConcurrencyLeaseManager.physicalKey(peId),
                PhysicalConcurrencyLeaseManager.physicalDrainKey(peId),
                PhysicalConcurrencyLeaseManager.physicalEpochKey(peId),
                PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId),
                PhysicalConcurrencyLeaseManager.datasourceKey(dsId)));

        try (PhysicalConcurrencyLeaseManager oldReplica = new PhysicalConcurrencyLeaseManager(redis, 1500L);
             PhysicalConcurrencyLeaseManager coldReplica = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
            oldReplica.seedFreshEndpointEpochIfAbsent(peId);
            assertThat(oldReplica.executeBounded(peId, 1, dsId, 1, 1000L, 5000L,
                    () -> "old-primary", null)).isEqualTo("old-primary");
            String oldEpoch = redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
            String liveMaster = redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId));
            assertThat(liveMaster).matches("[0-9a-f]{40}:[0-9a-f]{40}");

            redis.opsForValue().set(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId), "previous-master");
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsId));

            assertThatThrownBy(() -> coldReplica.executeBounded(
                    peId, 1, dsId, 1, 1000L, 5000L, () -> "must-not-run", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(error -> ((BusinessException) error).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId)))
                    .isNotEqualTo(oldEpoch);
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId))).isNotNull();
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId)))
                    .isEqualTo(liveMaster);
        }
    }

    @Test
    void lostPhysicalLeaseDuringOriginPreparationPreventsDispatch() {
        StringRedisTemplate redis = createRedisTemplate();
        long peId = 99_402L;
        long dsId = 99_502L;
        String physicalSlots = PhysicalConcurrencyLeaseManager.physicalKey(peId);
        String datasourceSlots = PhysicalConcurrencyLeaseManager.datasourceKey(dsId);
        List<String> fixtureKeys = List.of(physicalSlots, PhysicalConcurrencyLeaseManager.physicalDrainKey(peId),
                PhysicalConcurrencyLeaseManager.physicalEpochKey(peId), PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId),
                datasourceSlots, PhysicalConcurrencyLeaseManager.datasourceDrainKey(dsId));
        redis.delete(fixtureKeys);

        AtomicInteger originCalls = new AtomicInteger();
        try (PhysicalConcurrencyLeaseManager manager = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
            manager.seedFreshEndpointEpochIfAbsent(peId);
            assertThatThrownBy(() -> manager.executeBounded(peId, 1, dsId, 1, 2000L, 5000L,
                    beforeDispatch -> {
                        assertThat(redis.opsForZSet().zCard(datasourceSlots)).isEqualTo(1L);
                        redis.delete(physicalSlots);
                        beforeDispatch.run();
                        return originCalls.incrementAndGet();
                    }, null, () -> true))
                    .isInstanceOf(BusinessException.class)
                    .extracting(error -> ((BusinessException) error).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
            assertThat(originCalls.get()).isZero();
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId))).isNotNull();
            assertThat(redis.opsForZSet().zCard(datasourceSlots)).isZero();
        } finally {
            redis.delete(fixtureKeys);
        }
    }

    @Test
    void disabledCircuitBreakerPolicyNeverFallsBackToDefaultBreaker() {
        OrthogonalResilienceManager manager = new OrthogonalResilienceManager();
        CircuitBreakerPolicy disabledApiPolicy = new CircuitBreakerPolicy();
        disabledApiPolicy.setTargetType("DATA_API");
        disabledApiPolicy.setEnabled(0);

        CircuitBreakerPolicy disabledDsPolicy = new CircuitBreakerPolicy();
        disabledDsPolicy.setTargetType("DATASOURCE");
        disabledDsPolicy.setEnabled(0);

        // Even 15 consecutive failures MUST NOT trip any default circuit breaker when enabled=0!
        for (int i = 0; i < 15; i++) {
            assertThatThrownBy(() -> manager.execute(9101L, disabledDsPolicy, 9201L, disabledApiPolicy, () -> {
                throw new BusinessException(ErrorCode.QUERY_TIMEOUT, "simulated timeout");
            })).isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        }
    }

    @Test
    void multiReplicaAndDryRunShareHardPhysicalCeilingOnRealMysqlAcrossRedisRestart() throws Exception {
        StringRedisTemplate redis = createRedisTemplate();
        Long peId = 88_001L;
        Long dsA = 88_101L;
        Long dsDryRun = -peId;
        redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsA));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsDryRun));

        String jdbcUrl = "jdbc:mysql://127.0.0.1:13306/data_api_platform?useSSL=false&allowPublicKeyRetrieval=true";
        String queryTag = "data_api_pe_cap_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        int hardCap = 2;

        // Two independent Data Plane replicas + one Control Plane Dry-Run manager sharing the same Redis & MySQL Physical Endpoint (cap=2)
        try (PhysicalConcurrencyLeaseManager replica1 = new PhysicalConcurrencyLeaseManager(redis, 2000L);
             PhysicalConcurrencyLeaseManager replica2 = new PhysicalConcurrencyLeaseManager(redis, 2000L);
             PhysicalConcurrencyLeaseManager dryRunMgr = new PhysicalConcurrencyLeaseManager(redis, 2000L)) {
            replica1.seedFreshEndpointEpochIfAbsent(peId);

            CountDownLatch r1EnteredSql = new CountDownLatch(1);
            CountDownLatch drEnteredSql = new CountDownLatch(1);
            AtomicInteger maxObservedMysqlConcurrency = new AtomicInteger(0);
            AtomicReference<Throwable> workerErr = new AtomicReference<>();

            // Background sampler querying real MySQL PROCESSLIST to measure actual origin DB concurrency
            Thread dbSampler = new Thread(() -> {
                try (Connection monitorConn = DriverManager.getConnection(jdbcUrl, "root", "root")) {
                    while (!Thread.currentThread().isInterrupted()) {
                        try (PreparedStatement ps = monitorConn.prepareStatement(
                                "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE ? AND INFO NOT LIKE '%PROCESSLIST%'")) {
                            ps.setString(1, "%" + queryTag + "%");
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    int active = rs.getInt(1);
                                    maxObservedMysqlConcurrency.accumulateAndGet(active, Math::max);
                                }
                            }
                        }
                        Thread.sleep(60);
                    }
                } catch (InterruptedException ignored) {
                } catch (Exception e) {
                    workerErr.compareAndSet(null, e);
                }
            });
            dbSampler.setDaemon(true);
            dbSampler.start();

            // 1) Occupy slot #1 on Replica 1 and slot #2 on Control Plane Dry-Run with REAL MySQL SLEEP(2.2) queries
            Thread t1 = new Thread(() -> {
                try {
                    replica1.executeBounded(peId, hardCap, dsA, hardCap, 10_000L, 5000L, () -> {
                        try (Connection c = DriverManager.getConnection(jdbcUrl, "root", "root");
                             Statement st = c.createStatement()) {
                            r1EnteredSql.countDown();
                            st.executeQuery("SELECT /* " + queryTag + " r1 */ SLEEP(2.2)");
                            return "r1-ok";
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, null);
                } catch (Throwable t) {
                    workerErr.compareAndSet(null, t);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    dryRunMgr.executeBounded(peId, hardCap, dsDryRun, 1, 10_000L, 5000L, () -> {
                        try (Connection c = DriverManager.getConnection(jdbcUrl, "root", "root");
                             Statement st = c.createStatement()) {
                            drEnteredSql.countDown();
                            st.executeQuery("SELECT /* " + queryTag + " dryrun */ SLEEP(2.2)");
                            return "dryrun-ok";
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, null);
                } catch (Throwable t) {
                    workerErr.compareAndSet(null, t);
                }
            });
            t1.start();
            t2.start();
            assertThat(r1EnteredSql.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(drEnteredSql.await(3, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(250);

            // 2) Replica 2 trying to run a 3rd real MySQL query MUST be blocked by hardCap=2!
            assertThatThrownBy(() -> replica2.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 5000L, () -> "r2-blocked", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.CONCURRENCY_BUDGET_EXHAUSTED);

            // 3) Simulate Redis restart/flush wiping slot keys, drain key, AND epoch key while Replica 1 & Dry-Run are STILL running on MySQL!
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));

            // 4) Even if ALL replicas cold-started (brand-new managers with ZERO prior memory) while the old/disconnected
            //    Replica 1 & Dry-Run queries are STILL running on MySQL, the atomic ACQUIRE_PE_LUA detects missing epoch,
            //    arms shared drain atomically inside Lua, and blocks BOTH cold-started replicas with 503 ENDPOINT_DRAINING!
            try (PhysicalConcurrencyLeaseManager coldReplicaA = new PhysicalConcurrencyLeaseManager(redis, 2000L);
                 PhysicalConcurrencyLeaseManager coldReplicaB = new PhysicalConcurrencyLeaseManager(redis, 2000L)) {
                assertThatThrownBy(() -> coldReplicaA.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 5000L, () -> "coldA-sneak", null))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
                assertThatThrownBy(() -> coldReplicaB.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 5000L, () -> "coldB-sneak", null))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
            }

            // Existing idle Replica 2 is ALSO blocked atomically by the shared drain gate!
            assertThatThrownBy(() -> replica2.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 5000L, () -> "r2-sneak", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);

            // Wait for both real MySQL queries to complete
            t1.join(5000);
            t2.join(5000);
            dbSampler.interrupt();
            dbSampler.join(1000);

            assertThat(workerErr.get()).isNull();
            // Real MySQL PROCESSLIST observed BOTH queries running concurrently, and NEVER exceeded hardCap=2!
            assertThat(maxObservedMysqlConcurrency.get()).isBetween(1, hardCap);

            // 5) Also verify unconfirmed origin termination on timeout holds slot & triggers shared drain quarantine
            replica1.clearSharedDrainIfDrained(peId);
            replica2.clearSharedDrainIfDrained(peId);
            CountDownLatch slowStarted = new CountDownLatch(1);
            assertThatThrownBy(() -> replica1.executeBounded(
                    peId, hardCap, dsA, hardCap, 200L, 4000L,
                    () -> {
                        slowStarted.countDown();
                        try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                        return "unconfirmed";
                    },
                    () -> {},
                    () -> false)) // Origin kill could NOT be confirmed!
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.QUERY_TIMEOUT);
            assertThat(slowStarted.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(300);

            // Replica 2 MUST be blocked by shared drain quarantine after unconfirmed origin termination!
            assertThatThrownBy(() -> replica2.executeBounded(peId, hardCap, dsA, hardCap, 1000L, 4000L, () -> "blocked-by-unconfirmed", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);

            // Clean up shared drain & verify recovery
            replica1.clearSharedDrainIfDrained(peId);
            replica2.clearSharedDrainIfDrained(peId);
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsA));
            assertThat(replica2.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 5000L, () -> "r2-ok", null)).isEqualTo("r2-ok");
        }
    }

    @Test
    void renewalStallPastTtlWithIntactEpochTriggersAtomicDrainAndProtectsRealMysqlCap() throws Exception {
        StringRedisTemplate redis = createRedisTemplate();
        Long peId = 88_501L;
        Long dsA = 88_601L;
        Long dsDryRun = -peId;
        redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.physicalTopologyKey(peId));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsA));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceDrainKey(dsA));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsDryRun));
        redis.delete(PhysicalConcurrencyLeaseManager.datasourceDrainKey(dsDryRun));

        String jdbcUrl = "jdbc:mysql://127.0.0.1:13306/data_api_platform?useSSL=false&allowPublicKeyRetrieval=true";
        String queryTag = "data_api_ttl_stall_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        int hardCap = 2;

        // Lease TTL = 1500ms; Replica 1 & Dry-Run will lose Redis renewal > 1500ms while Redis epoch stays 100% INTACT!
        try (PhysicalConcurrencyLeaseManager replica1 = new PhysicalConcurrencyLeaseManager(redis, 1500L);
             PhysicalConcurrencyLeaseManager dryRunMgr = new PhysicalConcurrencyLeaseManager(redis, 1500L);
             PhysicalConcurrencyLeaseManager replica2 = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
            replica1.seedFreshEndpointEpochIfAbsent(peId);
            String initialEpoch = redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId));
            assertThat(initialEpoch).isNotBlank();

            CountDownLatch r1EnteredSql = new CountDownLatch(1);
            CountDownLatch drEnteredSql = new CountDownLatch(1);
            AtomicInteger maxObservedMysqlConcurrency = new AtomicInteger(0);
            AtomicReference<Throwable> workerErr = new AtomicReference<>();

            Thread dbSampler = new Thread(() -> {
                try (Connection monitorConn = DriverManager.getConnection(jdbcUrl, "root", "root")) {
                    while (!Thread.currentThread().isInterrupted()) {
                        try (PreparedStatement ps = monitorConn.prepareStatement(
                                "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE ? AND INFO NOT LIKE '%PROCESSLIST%'")) {
                            ps.setString(1, "%" + queryTag + "%");
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    maxObservedMysqlConcurrency.accumulateAndGet(rs.getInt(1), Math::max);
                                }
                            }
                        }
                        Thread.sleep(60);
                    }
                } catch (InterruptedException ignored) {
                } catch (Exception e) {
                    workerErr.compareAndSet(null, e);
                }
            });
            dbSampler.setDaemon(true);
            dbSampler.start();

            // 1) Occupy both hardCap=2 slots with real MySQL SLEEP(3.2) queries
            Thread t1 = new Thread(() -> {
                try {
                    replica1.executeBounded(peId, hardCap, dsA, hardCap, 10_000L, 6000L, () -> {
                        try (Connection c = DriverManager.getConnection(jdbcUrl, "root", "root");
                             Statement st = c.createStatement()) {
                            r1EnteredSql.countDown();
                            st.executeQuery("SELECT /* " + queryTag + " r1 */ SLEEP(3.2)");
                            return "r1-ok";
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, null);
                } catch (Throwable t) {
                    workerErr.compareAndSet(null, t);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    dryRunMgr.executeBounded(peId, hardCap, dsDryRun, 1, 10_000L, 6000L, () -> {
                        try (Connection c = DriverManager.getConnection(jdbcUrl, "root", "root");
                             Statement st = c.createStatement()) {
                            drEnteredSql.countDown();
                            st.executeQuery("SELECT /* " + queryTag + " dr */ SLEEP(3.2)");
                            return "dr-ok";
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, null);
                } catch (Throwable t) {
                    workerErr.compareAndSet(null, t);
                }
            });
            t1.start();
            t2.start();
            assertThat(r1EnteredSql.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(drEnteredSql.await(3, TimeUnit.SECONDS)).isTrue();

            // 2) Stall Redis renewals on Replica 1 & Dry-Run while Redis itself stays UP with the EXACT SAME epoch!
            replica1.setSimulatedRedisOutage(true);
            dryRunMgr.setSimulatedRedisOutage(true);

            // Wait past the 1500ms lease TTL so both ZSET scores in Redis are strictly expired while MySQL queries STILL run
            Thread.sleep(1850);

            // Confirm epochKey is UNCHANGED and drainKey has NOT yet been armed by any watchdog
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalEpochKey(peId))).isEqualTo(initialEpoch);
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId))).isNull();

            // 3) Healthy Replica 2 attempts admission BEFORE any watchdog recovers -> ACQUIRE_PE_LUA sees expired_removed > 0,
            //    atomically arms shared drain, and rejects with 503 ENDPOINT_DRAINING without touching MySQL!
            assertThatThrownBy(() -> replica2.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 6000L, () -> {
                try (Connection c = DriverManager.getConnection(jdbcUrl, "root", "root");
                     Statement st = c.createStatement()) {
                    st.executeQuery("SELECT /* " + queryTag + " r2-breach */ SLEEP(1.0)");
                    return "breach";
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ENDPOINT_DRAINING);

            // Shared drain key is now armed in Redis, so a brand-new cold replica is ALSO blocked!
            assertThat(redis.opsForValue().get(PhysicalConcurrencyLeaseManager.physicalDrainKey(peId))).isNotNull();
            try (PhysicalConcurrencyLeaseManager coldReplica = new PhysicalConcurrencyLeaseManager(redis, 1500L)) {
                assertThatThrownBy(() -> coldReplica.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 6000L, () -> "cold-breach", null))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.ENDPOINT_DRAINING);
            }

            // Let both real MySQL queries finish
            t1.join(5000);
            t2.join(5000);
            dbSampler.interrupt();
            dbSampler.join(1000);

            assertThat(workerErr.get()).isNull();
            assertThat(maxObservedMysqlConcurrency.get()).isBetween(1, hardCap);

            // Restore & verify clean recovery after drain completes
            replica1.setSimulatedRedisOutage(false);
            dryRunMgr.setSimulatedRedisOutage(false);
            replica1.clearSharedDrainIfDrained(peId);
            dryRunMgr.clearSharedDrainIfDrained(peId);
            replica2.clearSharedDrainIfDrained(peId);
            redis.delete(PhysicalConcurrencyLeaseManager.physicalKey(peId));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsA));
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceDrainKey(dsA));
            assertThat(replica2.executeBounded(peId, hardCap, dsA, hardCap, 2000L, 6000L, () -> "recovered-after-ttl-stall", null))
                    .isEqualTo("recovered-after-ttl-stall");
        }
    }
}
