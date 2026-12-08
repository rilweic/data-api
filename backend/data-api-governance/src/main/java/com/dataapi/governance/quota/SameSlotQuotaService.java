package com.dataapi.governance.quota;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.Subscription;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Access-governance Subscription Quota manager (non-billing) using Redis Cluster same-slot {subId} hash tags:
 *   KEYS[1] = quota:{subId}:day:{yyyyMMdd}
 *   KEYS[2] = quota:{subId}:month:{yyyyMM}
 *   KEYS[3] = quota:{subId}:res:{requestId}
 * Day + Month reserve is atomic all-or-nothing; refund is idempotent by requestId (ADR-0008).
 */
@Slf4j
public class SameSlotQuotaService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    /**
     * Atomic Day+Month Quota Reserve Lua (same slot via {subId}).
     * ARGV[1] = dayLimit (-1 if unlimited)
     * ARGV[2] = monthLimit (-1 if unlimited)
     * ARGV[3] = dayTtlSec (172800 = 2d)
     * ARGV[4] = monthTtlSec (2764800 = 32d)
     * ARGV[5] = markerTtlSec (600 = 10m)
     * Returns {allowed (1|0), rejectedType (0=ok, 1=day, 2=month)}
     */
    private static final String RESERVE_LUA = """
            local dayKey = KEYS[1]
            local monthKey = KEYS[2]
            local resKey = KEYS[3]
            local dayLimit = tonumber(ARGV[1])
            local monthLimit = tonumber(ARGV[2])
            local dayTtl = tonumber(ARGV[3])
            local monthTtl = tonumber(ARGV[4])
            local markerTtl = tonumber(ARGV[5])

            local dayUsed = tonumber(redis.call('GET', dayKey) or '0')
            if dayLimit >= 0 and dayUsed >= dayLimit then
                return {0, 1}
            end
            local monthUsed = tonumber(redis.call('GET', monthKey) or '0')
            if monthLimit >= 0 and monthUsed >= monthLimit then
                return {0, 2}
            end

            if dayLimit >= 0 then
                local newDay = redis.call('INCR', dayKey)
                if newDay == 1 then redis.call('EXPIRE', dayKey, dayTtl) end
            end
            if monthLimit >= 0 then
                local newMonth = redis.call('INCR', monthKey)
                if newMonth == 1 then redis.call('EXPIRE', monthKey, monthTtl) end
            end
            redis.call('SET', resKey, '1', 'EX', markerTtl)
            return {1, 0}
            """;

    /**
     * Idempotent Day+Month Quota Refund Lua (same slot via {subId}).
     * Only decrements if KEYS[3] (reservation marker for requestId) exists and is deleted atomically.
     * ARGV[1] = hadDayLimit (1|0)
     * ARGV[2] = hadMonthLimit (1|0)
     * Returns 1 if refunded, 0 if already refunded or expired.
     */
    private static final String REFUND_LUA = """
            local dayKey = KEYS[1]
            local monthKey = KEYS[2]
            local resKey = KEYS[3]
            local hadDay = tonumber(ARGV[1])
            local hadMonth = tonumber(ARGV[2])

            local deleted = redis.call('DEL', resKey)
            if deleted == 0 then
                return 0
            end
            if hadDay == 1 then
                local v = tonumber(redis.call('GET', dayKey) or '0')
                if v > 0 then redis.call('DECR', dayKey) end
            end
            if hadMonth == 1 then
                local v = tonumber(redis.call('GET', monthKey) or '0')
                if v > 0 then redis.call('DECR', monthKey) end
            end
            return 1
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> reserveScript;
    private final DefaultRedisScript<Long> refundScript;
    private final ConcurrentHashMap<String, AtomicLong> softLocalCounters = new ConcurrentHashMap<>();
    private final Set<String> localRefundedReservations = ConcurrentHashMap.newKeySet();

    @Data
    @Builder
    @AllArgsConstructor
    public static class QuotaReservation {
        private boolean reserved;
        private boolean redisBacked;
        private Long subscriptionId;
        private String requestId;
        private String dayKey;
        private String monthKey;
        private String resKey;
        private boolean hasDayLimit;
        private boolean hasMonthLimit;
    }

    public SameSlotQuotaService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.reserveScript = new DefaultRedisScript<>();
        this.reserveScript.setScriptText(RESERVE_LUA);
        this.reserveScript.setResultType(List.class);
        this.refundScript = new DefaultRedisScript<>();
        this.refundScript.setScriptText(REFUND_LUA);
        this.refundScript.setResultType(Long.class);
    }

    public static String dayKey(Long subId, LocalDate date) {
        return "quota:{" + subId + "}:day:" + date.format(DAY_FMT);
    }

    public static String monthKey(Long subId, LocalDate date) {
        return "quota:{" + subId + "}:month:" + date.format(MONTH_FMT);
    }

    public static String resKey(Long subId, String requestId) {
        return "quota:{" + subId + "}:res:" + requestId;
    }

    /**
     * Read-only pre-check executed BEFORE 5-tier QPS checks so quota-exhausted requests fail fast.
     */
    public void preCheckReadOnly(Subscription sub) {
        if (sub == null || (sub.getApprovedDailyQuota() == null && sub.getApprovedMonthlyQuota() == null)) {
            return;
        }
        LocalDate today = LocalDate.now(ZONE);
        try {
            if (sub.getApprovedDailyQuota() != null) {
                String v = redisTemplate.opsForValue().get(dayKey(sub.getId(), today));
                if (v != null && Long.parseLong(v) >= sub.getApprovedDailyQuota()) {
                    throw new BusinessException(ErrorCode.QUOTA_EXCEEDED, "Daily subscription quota exceeded");
                }
            }
            if (sub.getApprovedMonthlyQuota() != null) {
                String v = redisTemplate.opsForValue().get(monthKey(sub.getId(), today));
                if (v != null && Long.parseLong(v) >= sub.getApprovedMonthlyQuota()) {
                    throw new BusinessException(ErrorCode.QUOTA_EXCEEDED, "Monthly subscription quota exceeded");
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            if ("HARD".equalsIgnoreCase(sub.getQuotaMode())) {
                throw new BusinessException(ErrorCode.REDIS_STRICT_GUARD_UNAVAILABLE,
                        "HARD quota enforcement unavailable while Redis is unreachable");
            }
            log.warn("Redis unavailable during SOFT quota pre-check for subId={}; continuing with soft degradation", sub.getId());
        }
    }

    /**
     * Atomically reserves Day+Month quota AFTER all QPS gates have passed.
     */
    @SuppressWarnings("unchecked")
    public QuotaReservation reserve(Subscription sub, String requestId, int activeReplicaCount) {
        if (sub == null || (sub.getApprovedDailyQuota() == null && sub.getApprovedMonthlyQuota() == null)) {
            return QuotaReservation.builder().reserved(false).build();
        }
        LocalDate today = LocalDate.now(ZONE);
        String dKey = dayKey(sub.getId(), today);
        String mKey = monthKey(sub.getId(), today);
        String rKey = resKey(sub.getId(), requestId);
        long dayLimit = sub.getApprovedDailyQuota() != null ? sub.getApprovedDailyQuota() : -1L;
        long monthLimit = sub.getApprovedMonthlyQuota() != null ? sub.getApprovedMonthlyQuota() : -1L;

        try {
            List<Object> res = redisTemplate.execute(
                    reserveScript,
                    List.of(dKey, mKey, rKey),
                    String.valueOf(dayLimit),
                    String.valueOf(monthLimit),
                    "172800",
                    "2764800",
                    "600");
            if (res != null && res.size() >= 2) {
                long allowed = ((Number) res.get(0)).longValue();
                long rejectedType = ((Number) res.get(1)).longValue();
                if (allowed == 0L) {
                    String scope = rejectedType == 1L ? "Daily" : "Monthly";
                    throw new BusinessException(ErrorCode.QUOTA_EXCEEDED, scope + " subscription quota exceeded");
                }
                return QuotaReservation.builder()
                        .reserved(true)
                        .redisBacked(true)
                        .subscriptionId(sub.getId())
                        .requestId(requestId)
                        .dayKey(dKey)
                        .monthKey(mKey)
                        .resKey(rKey)
                        .hasDayLimit(dayLimit >= 0)
                        .hasMonthLimit(monthLimit >= 0)
                        .build();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            if ("HARD".equalsIgnoreCase(sub.getQuotaMode())) {
                throw new BusinessException(ErrorCode.REDIS_STRICT_GUARD_UNAVAILABLE,
                        "HARD quota reserve failed: Redis unavailable");
            }
            log.warn("Redis unavailable during SOFT quota reserve for subId={}; degrading locally", sub.getId());
            reserveLocalDayAndMonth(dKey, mKey, dayLimit, monthLimit, activeReplicaCount);
            return QuotaReservation.builder()
                    .reserved(true)
                    .redisBacked(false)
                    .subscriptionId(sub.getId())
                    .requestId(requestId)
                    .dayKey(dKey)
                    .monthKey(mKey)
                    .resKey(rKey)
                    .hasDayLimit(dayLimit >= 0)
                    .hasMonthLimit(monthLimit >= 0)
                    .build();
        }
        return QuotaReservation.builder().reserved(false).build();
    }

    private void reserveLocalDayAndMonth(String dayKey, String monthKey, long dayLimit,
                                         long monthLimit, int activeReplicaCount) {
        synchronized (softLocalCounters) {
            long dayCap = localCap(dayLimit, activeReplicaCount);
            long monthCap = localCap(monthLimit, activeReplicaCount);
            AtomicLong dayCounter = dayLimit >= 0
                    ? softLocalCounters.computeIfAbsent(dayKey, k -> new AtomicLong(0)) : null;
            AtomicLong monthCounter = monthLimit >= 0
                    ? softLocalCounters.computeIfAbsent(monthKey, k -> new AtomicLong(0)) : null;
            if (dayCounter != null && dayCounter.get() >= dayCap) {
                throw new BusinessException(ErrorCode.QUOTA_EXCEEDED,
                        "Soft local daily quota exceeded during Redis outage");
            }
            if (monthCounter != null && monthCounter.get() >= monthCap) {
                throw new BusinessException(ErrorCode.QUOTA_EXCEEDED,
                        "Soft local monthly quota exceeded during Redis outage");
            }
            if (dayCounter != null) dayCounter.incrementAndGet();
            if (monthCounter != null) monthCounter.incrementAndGet();
        }
    }

    private long localCap(long limit, int activeReplicaCount) {
        return limit < 0 ? Long.MAX_VALUE : Math.max(1L, limit / Math.max(1, activeReplicaCount));
    }

    private void decrementLocalCounter(String key) {
        AtomicLong counter = softLocalCounters.get(key);
        if (counter != null) counter.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    /**
     * Atomically and idempotently refunds Day+Month quota on 5xx, STATIC_JSON, or STALE_CACHE outcomes.
     * Safe to invoke multiple times for the same requestId.
     */
    public boolean refundIdempotent(QuotaReservation reservation) {
        if (reservation == null || !reservation.isReserved()) {
            return false;
        }
        if (!reservation.isRedisBacked()) {
            synchronized (softLocalCounters) {
                if (!localRefundedReservations.add(reservation.getResKey())) return false;
                if (reservation.isHasDayLimit()) decrementLocalCounter(reservation.getDayKey());
                if (reservation.isHasMonthLimit()) decrementLocalCounter(reservation.getMonthKey());
            }
            return true;
        }
        try {
            Long refunded = redisTemplate.execute(
                    refundScript,
                    List.of(reservation.getDayKey(), reservation.getMonthKey(), reservation.getResKey()),
                    reservation.isHasDayLimit() ? "1" : "0",
                    reservation.isHasMonthLimit() ? "1" : "0");
            return refunded != null && refunded == 1L;
        } catch (Exception e) {
            log.warn("Failed to refund quota for subId={} requestId={}", reservation.getSubscriptionId(), reservation.getRequestId(), e);
            return false;
        }
    }
}
