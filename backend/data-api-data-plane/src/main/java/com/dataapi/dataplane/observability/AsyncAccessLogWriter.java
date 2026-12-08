package com.dataapi.dataplane.observability;

import com.dataapi.domain.entity.AccessLog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Non-blocking asynchronous batch writer to platform MySQL partitioned access_log table.
 * Never blocks Data Plane request threads; drops and counts overflow if queue saturates.
 */
@Slf4j
@Service
public class AsyncAccessLogWriter {

    private static final int QUEUE_CAPACITY = 10_000;
    private static final int BATCH_SIZE = 200;

    private static final String INSERT_SQL = """
            INSERT INTO access_log (
                request_id, requested_at, workspace_code, api_id, api_version_id, api_version_tag,
                datasource_id, physical_endpoint_id, app_id, cred_id, app_key, client_ip,
                http_method, request_path, http_status, error_code, governance_outcome,
                quota_charged, total_latency_ms, query_latency_ms, row_count, error_message
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ArrayBlockingQueue<AccessLog> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Counter droppedCounter;

    public AsyncAccessLogWriter(JdbcTemplate jdbcTemplate, MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.droppedCounter = Counter.builder("dataapi_access_log_dropped_total")
                .description("Number of access log events dropped due to full ring buffer")
                .register(meterRegistry);
    }

    public void offer(AccessLog entry) {
        if (entry == null) return;
        if (entry.getRequestedAt() == null) {
            entry.setRequestedAt(LocalDateTime.now());
        }
        if (entry.getErrorMessage() != null && entry.getErrorMessage().length() > 512) {
            entry.setErrorMessage(entry.getErrorMessage().substring(0, 512));
        }
        if (!queue.offer(entry)) {
            droppedCounter.increment();
        }
    }

    @Scheduled(fixedDelay = 500L)
    public void flushBatch() {
        List<AccessLog> batch = new ArrayList<>(BATCH_SIZE);
        queue.drainTo(batch, BATCH_SIZE);
        if (batch.isEmpty()) {
            return;
        }
        try {
            jdbcTemplate.batchUpdate(INSERT_SQL, batch, batch.size(), (ps, row) -> {
                ps.setString(1, row.getRequestId());
                ps.setTimestamp(2, Timestamp.valueOf(row.getRequestedAt()));
                ps.setString(3, row.getWorkspaceCode());
                ps.setObject(4, row.getApiId());
                ps.setObject(5, row.getApiVersionId());
                ps.setString(6, row.getApiVersionTag());
                ps.setObject(7, row.getDatasourceId());
                ps.setObject(8, row.getPhysicalEndpointId());
                ps.setObject(9, row.getAppId());
                ps.setObject(10, row.getCredId());
                ps.setString(11, row.getAppKey());
                ps.setString(12, row.getClientIp());
                ps.setString(13, row.getHttpMethod());
                ps.setString(14, row.getRequestPath());
                ps.setInt(15, row.getHttpStatus() != null ? row.getHttpStatus() : 500);
                ps.setString(16, row.getErrorCode());
                ps.setString(17, row.getGovernanceOutcome());
                ps.setInt(18, row.getQuotaCharged() != null ? row.getQuotaCharged() : 0);
                ps.setInt(19, row.getTotalLatencyMs() != null ? row.getTotalLatencyMs() : 0);
                ps.setInt(20, row.getQueryLatencyMs() != null ? row.getQueryLatencyMs() : 0);
                ps.setInt(21, row.getRowCount() != null ? row.getRowCount() : 0);
                ps.setString(22, row.getErrorMessage());
            });
        } catch (Exception e) {
            log.warn("Batch insert of {} access_log rows failed: {}", batch.size(), e.getMessage());
        }
    }

    @PreDestroy
    public void shutdownFlush() {
        while (!queue.isEmpty()) {
            flushBatch();
        }
    }
}
