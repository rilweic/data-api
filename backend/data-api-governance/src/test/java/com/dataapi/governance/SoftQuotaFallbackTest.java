package com.dataapi.governance;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.Subscription;
import com.dataapi.governance.quota.SameSlotQuotaService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SoftQuotaFallbackTest {

    private StringRedisTemplate unavailableRedis() {
        return new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new RedisConnectionFailureException("Redis unavailable for fallback test");
            }
        };
    }

    @Test
    void softFallbackEnforcesMonthAndRefundsBothPeriodsIdempotently() {
        SameSlotQuotaService service = new SameSlotQuotaService(unavailableRedis());
        Subscription subscription = new Subscription();
        subscription.setId(991001L);
        subscription.setQuotaMode("SOFT");
        subscription.setApprovedDailyQuota(10L);
        subscription.setApprovedMonthlyQuota(2L);

        var first = service.reserve(subscription, "local-1", 1);
        service.reserve(subscription, "local-2", 1);
        assertThatThrownBy(() -> service.reserve(subscription, "local-3", 1))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);

        assertThat(service.refundIdempotent(first)).isTrue();
        assertThat(service.refundIdempotent(first)).isFalse();
        var afterRefund = service.reserve(subscription, "local-4", 1);
        assertThat(afterRefund.isReserved()).isTrue();
    }

    @Test
    void softFallbackScalesLocalCapsByLastKnownReplicaCount() {
        SameSlotQuotaService service = new SameSlotQuotaService(unavailableRedis());
        Subscription subscription = new Subscription();
        subscription.setId(991002L);
        subscription.setQuotaMode("SOFT");
        subscription.setApprovedDailyQuota(4L);
        subscription.setApprovedMonthlyQuota(6L);

        service.reserve(subscription, "replica-1", 2);
        service.reserve(subscription, "replica-2", 2);
        assertThatThrownBy(() -> service.reserve(subscription, "replica-3", 2))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);
    }
}
