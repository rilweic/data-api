package com.dataapi.dataplane.observability;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

/**
 * Records Data Plane observability metrics both to Micrometer (/actuator/prometheus)
 * and Redis minute-level counters (metrics:min:{yyyyMMddHHmm}) for Console ECharts dashboards.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RuntimeMetricsRecorder {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MIN_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    private final MeterRegistry meterRegistry;
    private final StringRedisTemplate redisTemplate;

    public void record(String workspaceCode, String governanceOutcome, int httpStatus, long totalLatencyMs) {
        String ws = workspaceCode != null ? workspaceCode : "unknown";
        String outcome = governanceOutcome != null ? governanceOutcome : "UNKNOWN";

        meterRegistry.counter("dataapi_requests_total",
                "workspace", ws,
                "outcome", outcome,
                "status", String.valueOf(httpStatus)).increment();

        meterRegistry.timer("dataapi_request_latency",
                "workspace", ws,
                "outcome", outcome).record(totalLatencyMs, TimeUnit.MILLISECONDS);

        try {
            String minute = LocalDateTime.now(ZONE).format(MIN_FMT);
            incrementMinuteBucket("metrics:min:" + minute, httpStatus, totalLatencyMs);
            incrementMinuteBucket("metrics:min:" + ws + ":" + minute, httpStatus, totalLatencyMs);
        } catch (Exception e) {
            log.debug("Redis minute metrics update skipped: {}", e.getMessage());
        }
    }

    public void recordMaskingMiss(Long apiVersionId) {
        meterRegistry.counter("dataapi_masking_unmatched_total",
                "version", String.valueOf(apiVersionId)).increment();
    }

    private void incrementMinuteBucket(String key, int httpStatus, long totalLatencyMs) {
        redisTemplate.opsForHash().increment(key, "total", 1L);
        redisTemplate.opsForHash().increment(key, "latency_sum_ms", Math.max(0L, totalLatencyMs));
        if (httpStatus >= 200 && httpStatus < 300) {
            redisTemplate.opsForHash().increment(key, "success", 1L);
        } else if (httpStatus == 429) {
            redisTemplate.opsForHash().increment(key, "rate_limited", 1L);
        } else if (httpStatus == 503 || httpStatus == 504) {
            redisTemplate.opsForHash().increment(key, "circuit_or_timeout", 1L);
        } else {
            redisTemplate.opsForHash().increment(key, "error", 1L);
        }
        redisTemplate.expire(key, Duration.ofHours(24));
    }
}
