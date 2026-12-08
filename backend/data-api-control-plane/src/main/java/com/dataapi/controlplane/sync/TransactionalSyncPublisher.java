package com.dataapi.controlplane.sync;

import com.dataapi.domain.entity.MetadataChangeLog;
import com.dataapi.domain.mapper.MetadataChangeLogMapper;
import com.dataapi.domain.mapper.MetadataSyncSequenceMapper;
import com.dataapi.domain.sync.MetadataSyncEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

/**
 * Allocates strictly contiguous metadata change versions inside the caller's active DB transaction
 * using SELECT ... FOR UPDATE on metadata_sync_sequence (no AUTO_INCREMENT rollback holes),
 * and publishes Redis Pub/Sub events strictly afterCommit (ADR-0008).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionalSyncPublisher {

    private final MetadataSyncSequenceMapper sequenceMapper;
    private final MetadataChangeLogMapper changeLogMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${data-api.sync.redis-channel:dataapi:sync:events}")
    private String redisChannel;

    /**
     * MUST be called inside an active @Transactional method.
     */
    public long recordAndSchedulePublish(String domain, Long targetId, String operation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("recordAndSchedulePublish must execute inside an active DB transaction");
        }
        Long current = sequenceMapper.lockAndGetCurrentVersion();
        long nextVersion = (current == null ? 0L : current) + 1L;
        sequenceMapper.updateVersion(nextVersion);

        MetadataChangeLog entry = MetadataChangeLog.builder()
                .version(nextVersion)
                .domain(domain)
                .targetId(targetId)
                .operation(operation)
                .createdAt(LocalDateTime.now())
                .build();
        changeLogMapper.insert(entry);

        MetadataSyncEvent event = MetadataSyncEvent.builder()
                .version(nextVersion)
                .domain(domain)
                .targetId(targetId)
                .operation(operation)
                .build();

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    String payload = objectMapper.writeValueAsString(event);
                    redisTemplate.convertAndSend(redisChannel, payload);
                    log.debug("Published metadata sync event version={} domain={} targetId={}",
                            nextVersion, domain, targetId);
                } catch (Exception e) {
                    // Safe: Data Plane 10s reconciliation catches up via metadata_change_log
                    log.warn("Failed to publish Redis sync event version={}; Data Plane reconciliation will catch up",
                            nextVersion, e);
                }
            }
        });
        return nextVersion;
    }
}
