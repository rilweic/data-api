package com.dataapi.controlplane.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Maintains MySQL RANGE (TO_DAYS(requested_at)) daily partitions for access_log:
 * - Pre-creates daily partitions across year boundaries (including 2026-12-31 whose cutoff equals p_initial's 2027-01-01 upper bound).
 * - Enforces retention on BOTH daily p_YYYYMMDD partitions AND catch-all p_initial / p_legacy_* / p_gap_* partitions
 *   (dropping when fully expired or deleting expired rows inside straddling catch-all partitions).
 */
@Slf4j
@Service
public class AccessLogPartitionMaintenance {

    private static final DateTimeFormatter NAME_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;
    private final String tableName;
    private final int retentionDays;
    private final int precreateDays;

    @Autowired
    public AccessLogPartitionMaintenance(JdbcTemplate jdbcTemplate,
                                         @Value("${data-api.access-log.partition-retention-days:30}") int retentionDays,
                                         @Value("${data-api.access-log.precreate-days:7}") int precreateDays) {
        this(jdbcTemplate, "access_log", retentionDays, precreateDays);
    }

    public AccessLogPartitionMaintenance(JdbcTemplate jdbcTemplate,
                                         String tableName,
                                         int retentionDays,
                                         int precreateDays) {
        if (tableName == null || !tableName.matches("[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("Invalid partition table name: " + tableName);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.tableName = tableName;
        this.retentionDays = Math.max(1, retentionDays);
        this.precreateDays = Math.max(1, precreateDays);
    }

    @Scheduled(cron = "${data-api.access-log.maintenance-cron:0 20 0 * * *}")
    public void maintainPartitions() {
        try {
            precreatePartitions();
            dropExpiredPartitions();
        } catch (Exception e) {
            log.error("Access Log partition maintenance failed", e);
        }
    }

    public void precreatePartitions() {
        precreatePartitions(LocalDate.now(ZONE));
    }

    public void precreatePartitions(LocalDate today) {
        List<ExistingPartition> partitions = loadExistingPartitions();
        Set<String> existingNames = partitions.stream()
                .map(p -> p.name().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        ExistingPartition initialPart = null;
        long initialPrevUpper = Long.MIN_VALUE;
        ExistingPartition futurePart = null;
        long futurePrevUpper = Long.MIN_VALUE;

        long runningPrev = Long.MIN_VALUE;
        for (ExistingPartition p : partitions) {
            if ("p_initial".equalsIgnoreCase(p.name())) {
                initialPart = p;
                initialPrevUpper = runningPrev;
            } else if ("p_future".equalsIgnoreCase(p.name())) {
                futurePart = p;
                futurePrevUpper = runningPrev;
            }
            if (!p.isMaxValue()) {
                runningPrev = p.upperDays();
            }
        }

        List<PartitionDef> initialDefinitions = new ArrayList<>();
        List<PartitionDef> futureDefinitions = new ArrayList<>();

        for (int i = 0; i <= precreateDays; i++) {
            LocalDate day = today.plusDays(i);
            LocalDate cutoff = day.plusDays(1);
            String name = "p_" + day.format(NAME_DATE);
            if (existingNames.contains(name)) {
                continue;
            }
            long cutoffDays = toMysqlDays(cutoff);
            if (initialPart != null && !initialPart.isMaxValue()
                    && cutoffDays > initialPrevUpper && cutoffDays <= initialPart.upperDays()) {
                initialDefinitions.add(new PartitionDef(name, day, cutoff, cutoffDays));
            } else if (futurePart != null && cutoffDays > futurePrevUpper) {
                futureDefinitions.add(new PartitionDef(name, day, cutoff, cutoffDays));
            }
        }

        if (initialPart != null && !initialDefinitions.isEmpty()) {
            initialDefinitions.sort(Comparator.comparingLong(PartitionDef::cutoffDays));
            PartitionDef first = initialDefinitions.get(0);
            PartitionDef last = initialDefinitions.get(initialDefinitions.size() - 1);
            List<String> clauses = new ArrayList<>();

            if (last.cutoffDays() == initialPart.upperDays()) {
                // Crossing the exact upper bound of p_initial (e.g., 2026-12-31 -> 2027-01-01):
                // Retain a narrower p_initial BEFORE first.day only if earlier dates are still in p_initial.
                long firstDayStart = toMysqlDays(first.day());
                if (firstDayStart > initialPrevUpper) {
                    clauses.add("PARTITION p_initial VALUES LESS THAN (TO_DAYS('" + first.day() + "'))");
                }
                for (PartitionDef def : initialDefinitions) {
                    clauses.add("PARTITION " + def.name() + " VALUES LESS THAN (TO_DAYS('" + def.cutoff() + "'))");
                }
            } else {
                // Preserve any earlier range before first.day in a dedicated catch-all partition so daily p_YYYYMMDD
                // partitions never absorb older rows and stay strictly bounded to a single calendar day.
                long firstDayStart = toMysqlDays(first.day());
                if (firstDayStart > initialPrevUpper) {
                    String legacyName = "p_legacy_" + first.day().format(NAME_DATE);
                    clauses.add("PARTITION " + legacyName + " VALUES LESS THAN (TO_DAYS('" + first.day() + "'))");
                }
                for (PartitionDef def : initialDefinitions) {
                    clauses.add("PARTITION " + def.name() + " VALUES LESS THAN (TO_DAYS('" + def.cutoff() + "'))");
                }
                clauses.add("PARTITION p_initial VALUES LESS THAN (" + initialPart.upperDays() + ")");
            }
            jdbcTemplate.execute("ALTER TABLE " + tableName + " REORGANIZE PARTITION " + initialPart.name()
                    + " INTO (\n" + String.join(",\n", clauses) + "\n)");
        }

        if (futurePart != null && !futureDefinitions.isEmpty()) {
            futureDefinitions.sort(Comparator.comparingLong(PartitionDef::cutoffDays));
            List<String> clauses = new ArrayList<>();
            PartitionDef firstFuture = futureDefinitions.get(0);
            long firstFutureStart = toMysqlDays(firstFuture.day());
            if (futurePrevUpper != Long.MIN_VALUE && firstFutureStart > futurePrevUpper) {
                String gapName = "p_gap_" + firstFuture.day().format(NAME_DATE);
                clauses.add("PARTITION " + gapName + " VALUES LESS THAN (TO_DAYS('" + firstFuture.day() + "'))");
            }
            for (PartitionDef def : futureDefinitions) {
                clauses.add("PARTITION " + def.name() + " VALUES LESS THAN (TO_DAYS('" + def.cutoff() + "'))");
            }
            clauses.add("PARTITION p_future VALUES LESS THAN MAXVALUE");
            jdbcTemplate.execute("ALTER TABLE " + tableName + " REORGANIZE PARTITION " + futurePart.name()
                    + " INTO (\n" + String.join(",\n", clauses) + "\n)");
        }
    }

    public void dropExpiredPartitions() {
        dropExpiredPartitions(LocalDate.now(ZONE));
    }

    public void dropExpiredPartitions(LocalDate today) {
        LocalDate cutoff = today.minusDays(retentionDays);
        long cutoffDays = toMysqlDays(cutoff);
        List<ExistingPartition> partitions = loadExistingPartitions();

        List<String> toDrop = new ArrayList<>();
        for (ExistingPartition p : partitions) {
            if (p.isMaxValue()) {
                continue;
            }
            // Any partition whose entire upper bound is <= retention cutoff (including p_initial / p_legacy_*) is safely dropped
            if (p.upperDays() <= cutoffDays) {
                toDrop.add(p.name());
            } else if (!p.name().matches("(?i)p_\\d{8}")) {
                // Catch-all partition (e.g., p_initial or p_legacy_*) still spanning across cutoff: purge expired rows inside it
                jdbcTemplate.update(
                        "DELETE FROM " + tableName + " PARTITION (" + p.name() + ") WHERE requested_at < ?",
                        Timestamp.valueOf(cutoff.atStartOfDay()));
            }
        }
        if (!toDrop.isEmpty()) {
            jdbcTemplate.execute("ALTER TABLE " + tableName + " DROP PARTITION " + String.join(",", toDrop));
        }
    }

    private List<ExistingPartition> loadExistingPartitions() {
        return jdbcTemplate.query("""
                SELECT PARTITION_NAME, PARTITION_DESCRIPTION
                FROM INFORMATION_SCHEMA.PARTITIONS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = ?
                  AND PARTITION_NAME IS NOT NULL
                ORDER BY PARTITION_ORDINAL_POSITION ASC
                """, (rs, rowNum) -> {
            String name = rs.getString("PARTITION_NAME");
            String desc = rs.getString("PARTITION_DESCRIPTION");
            boolean maxVal = desc == null || "MAXVALUE".equalsIgnoreCase(desc.trim());
            long upper = maxVal ? Long.MAX_VALUE : Long.parseLong(desc.trim());
            return new ExistingPartition(name, upper, maxVal);
        }, tableName);
    }

    private long toMysqlDays(LocalDate date) {
        Long days = jdbcTemplate.queryForObject("SELECT TO_DAYS(?)", Long.class, date.toString());
        return days != null ? days : 0L;
    }

    private record ExistingPartition(String name, long upperDays, boolean isMaxValue) {}

    private record PartitionDef(String name, LocalDate day, LocalDate cutoff, long cutoffDays) {}
}
