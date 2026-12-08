package com.dataapi.governance.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;

/**
 * Redis L2 response cache supporting logical TTL + extended stale TTL for STALE_CACHE fallback.
 * Keys always embed dsPolicyEpoch and apiCacheEpoch so whitelist narrowing instantly invalidates stale data.
 */
@Slf4j
public class L2ResponseCacheService {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CachedEnvelope {
        private long logicalExpireAtMs;
        private String payloadJson;

        public boolean isFresh(long nowMs) {
            return nowMs <= logicalExpireAtMs;
        }
    }

    public L2ResponseCacheService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public Optional<CachedEnvelope> get(String cacheKey) {
        try {
            String raw = redisTemplate.opsForValue().get(cacheKey);
            if (raw == null) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(raw, CachedEnvelope.class));
        } catch (Exception e) {
            log.debug("L2 cache read failed for key={}: {}", cacheKey, e.getMessage());
            return Optional.empty();
        }
    }

    public void put(String cacheKey, String payloadJson, int l2TtlSeconds, int staleTtlSeconds) {
        try {
            long logicalExpireAt = System.currentTimeMillis() + Math.max(1, l2TtlSeconds) * 1000L;
            long physicalTtlSec = Math.max(1L, l2TtlSeconds) + Math.max(0L, staleTtlSeconds);
            CachedEnvelope env = new CachedEnvelope(logicalExpireAt, payloadJson);
            redisTemplate.opsForValue().set(cacheKey, objectMapper.writeValueAsString(env), Duration.ofSeconds(physicalTtlSec));
        } catch (Exception e) {
            log.debug("L2 cache write failed for key={}: {}", cacheKey, e.getMessage());
        }
    }
}
