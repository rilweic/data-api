package com.dataapi.dataplane.sync;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component
public class DataPlaneNodeHeartbeat {

    private static final String ACTIVE_NODES_KEY = "dataapi:sync:active_nodes";

    private final StringRedisTemplate redisTemplate;
    private final String nodeId = UUID.randomUUID().toString();
    private final long heartbeatTtlMs;
    private final AtomicInteger activeReplicaCount = new AtomicInteger(1);

    public DataPlaneNodeHeartbeat(StringRedisTemplate redisTemplate,
                                  @Value("${data-api.sync.node-heartbeat-ttl-seconds:15}") long heartbeatTtlSeconds) {
        this.redisTemplate = redisTemplate;
        this.heartbeatTtlMs = TimeUnit.SECONDS.toMillis(Math.max(2L, heartbeatTtlSeconds));
    }

    @PostConstruct
    public void register() {
        heartbeat();
    }

    @Scheduled(fixedDelayString = "${data-api.sync.node-heartbeat-interval-ms:5000}")
    public void heartbeat() {
        try {
            long now = System.currentTimeMillis();
            redisTemplate.opsForZSet().add(ACTIVE_NODES_KEY, nodeId, now + heartbeatTtlMs);
            redisTemplate.opsForZSet().removeRangeByScore(ACTIVE_NODES_KEY, Double.NEGATIVE_INFINITY, now);
            Long count = redisTemplate.opsForZSet().zCard(ACTIVE_NODES_KEY);
            if (count != null && count > 0) activeReplicaCount.set(count.intValue());
        } catch (Exception e) {
            log.debug("Data Plane heartbeat skipped; retaining last active replica count={}",
                    activeReplicaCount.get(), e);
        }
    }

    public int getActiveReplicaCount() {
        return Math.max(1, activeReplicaCount.get());
    }

    @PreDestroy
    public void unregister() {
        try {
            redisTemplate.opsForZSet().remove(ACTIVE_NODES_KEY, nodeId);
        } catch (Exception e) {
            log.debug("Data Plane heartbeat cleanup skipped", e);
        }
    }
}
