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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
            redis.delete(PhysicalConcurrencyLeaseManager.datasourceKey(dsId));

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

            // After drain completes, new origin queries resume cleanly
            String ok = leaseMgr.executeBounded(peId, 1, dsId, 1, 1000L, 5000L, () -> "recovered-ok", null);
            assertThat(ok).isEqualTo("recovered-ok");
            assertThat(leaseMgr.getCurrentRedisLeaseCount(peId)).isEqualTo(0L);
        }
    }
}
