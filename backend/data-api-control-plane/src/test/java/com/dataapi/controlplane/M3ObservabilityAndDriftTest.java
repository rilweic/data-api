package com.dataapi.controlplane;

import com.dataapi.controlplane.service.AccessLogPartitionMaintenance;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DatasourceService;
import com.dataapi.controlplane.service.OpenApiExportService;
import com.dataapi.controlplane.service.SchemaDriftService;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.mapper.DataApiMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M3 Integration Test verifying Schema Drift detection on column drop (without mutating live API Versions)
 * and dynamic OpenAPI 3.0.3 JSON + curl/Java/Python snippet export.
 */
@SpringBootTest
class M3ObservabilityAndDriftTest {

    @Autowired private DatasourceService datasourceService;
    @Autowired private DataApiService dataApiService;
    @Autowired private SchemaDriftService schemaDriftService;
    @Autowired private OpenApiExportService openApiExportService;
    @Autowired private DataApiMapper dataApiMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void detectsSchemaDriftOnDroppedColumnAndExportsOpenApi3() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tableName = "drift_tbl_" + suffix;
        jdbcTemplate.execute("CREATE TABLE " + tableName + " (id BIGINT PRIMARY KEY, title VARCHAR(64), legacy_col VARCHAR(32))");
        try {
            DatasourceEntity ds = datasourceService.create(
                    1L, "drift_ds_" + suffix, "Drift Test DS", "MYSQL",
                    EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                    "root", "root",
                    List.of(tableName),
                    new BudgetConfig(10, 5000, 10000), 1L);

            DataApi api = dataApiService.createApi(1L, "drift_api_" + suffix, "Drift Test API",
                    "Testing schema drift & OpenAPI", "GET", "/drift-" + suffix, "OPEN", 1L);
            ApiVersion v1 = dataApiService.createDraftVersion(
                    api.getId(), ds.getId(), "v1", "TEMPLATE", tableName, null,
                    "SELECT id, title, legacy_col FROM " + tableName,
                    "[{\"name\":\"title\",\"type\":\"STRING\",\"required\":true}]",
                    "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"},\"title\":{\"type\":\"string\"}}}",
                    null, null, null, 1L);
            dataApiService.publishVersion(v1.getId(), 1L);

            // 1. Initial baseline metadata sync -> no drift
            SchemaDriftService.DriftReport baseline = schemaDriftService.syncAndDetectDrift(ds.getId());
            assertThat(baseline.getSyncedDatasets()).isEqualTo(1);
            assertThat(baseline.getDriftedDatasets()).isEmpty();

            // 2. Drop column on underlying MySQL table -> sync detects DRIFT_DETECTED without mutating v1!
            jdbcTemplate.execute("ALTER TABLE " + tableName + " DROP COLUMN legacy_col");
            SchemaDriftService.DriftReport drift = schemaDriftService.syncAndDetectDrift(ds.getId());
            assertThat(drift.getDriftedDatasets()).containsExactly(tableName);
            assertThat(drift.getAffectedApiIds()).contains(api.getId());

            DataApi reloaded = dataApiMapper.selectById(api.getId());
            assertThat(reloaded.getDriftStatus()).isEqualTo("DRIFT_DETECTED");
            assertThat(reloaded.getDriftDetail()).contains("legacy_col");

            jdbcTemplate.execute("ALTER TABLE " + tableName + " ADD COLUMN legacy_col VARCHAR(32)");
            schemaDriftService.syncAndDetectDrift(ds.getId());
            assertThat(dataApiMapper.selectById(api.getId()).getDriftStatus()).isEqualTo("NORMAL");

            // 3. Export OpenAPI 3.0.3 JSON & multi-language snippets
            OpenApiExportService.ApiDocBundle doc = openApiExportService.generateForVersion(v1.getId(), "http://127.0.0.1:8081");
            assertThat(doc.getOpenApiJson()).contains("\"openapi\" : \"3.0.3\"")
                    .contains("/api/default/v1/drift-" + suffix)
                    .contains("\"title\"").contains("\"required\" : true");
            assertThat(doc.getCodeSnippets().get("java")).contains("HttpClient.newHttpClient()");
            assertThat(doc.getCodeSnippets()).containsKeys("curl", "python", "java");
            assertThat(doc.getCodeSnippets().get("curl")).contains("/oauth/token");
            assertThat(doc.getCodeSnippets().get("python")).contains("X-Signature");
        } finally {
            jdbcTemplate.execute("DROP TABLE IF EXISTS " + tableName);
        }
    }

    @Test
    void accessLogPartitionMaintenanceHandlesYearBoundaryAndPurgesPInitial() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String partTable = "access_log_part_test_" + suffix;
        jdbcTemplate.execute("""
                CREATE TABLE %s (
                    id BIGINT AUTO_INCREMENT,
                    request_id VARCHAR(64) NOT NULL,
                    requested_at DATETIME(3) NOT NULL,
                    PRIMARY KEY (id, requested_at)
                ) ENGINE=InnoDB PARTITION BY RANGE (TO_DAYS(requested_at)) (
                    PARTITION p_initial VALUES LESS THAN (TO_DAYS('2027-01-01')),
                    PARTITION p_future VALUES LESS THAN MAXVALUE
                )
                """.formatted(partTable));
        try {
            jdbcTemplate.update("INSERT INTO " + partTable + " (request_id, requested_at) VALUES (?, ?)",
                    "req-old-in-initial", "2026-11-01 10:00:00.000");
            jdbcTemplate.update("INSERT INTO " + partTable + " (request_id, requested_at) VALUES (?, ?)",
                    "req-recent-in-initial", "2026-12-20 10:00:00.000");
            jdbcTemplate.update("INSERT INTO " + partTable + " (request_id, requested_at) VALUES (?, ?)",
                    "req-year-end", "2026-12-31 23:30:00.000");
            jdbcTemplate.update("INSERT INTO " + partTable + " (request_id, requested_at) VALUES (?, ?)",
                    "req-next-year", "2027-01-02 09:00:00.000");

            AccessLogPartitionMaintenance maintenance = new AccessLogPartitionMaintenance(jdbcTemplate, partTable, 30, 7);

            // 1) Cross-year precreation from 2026-12-28 MUST create p_20261231 (not skip 2027-01-01 cutoff!) + 2027-01-01..04
            maintenance.precreatePartitions(LocalDate.of(2026, 12, 28));
            // Idempotent re-run must be a safe no-op
            maintenance.precreatePartitions(LocalDate.of(2026, 12, 28));

            List<String> partNames = jdbcTemplate.queryForList(
                    "SELECT PARTITION_NAME FROM INFORMATION_SCHEMA.PARTITIONS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY PARTITION_ORDINAL_POSITION ASC",
                    String.class, partTable);
            assertThat(partNames).contains("p_initial", "p_20261228", "p_20261229", "p_20261230", "p_20261231",
                    "p_20270101", "p_20270102", "p_20270103", "p_20270104", "p_future");

            // 2026-12-31 log MUST physically live in p_20261231, NOT p_initial!
            Integer yearEndInDec31 = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + partTable + " PARTITION (p_20261231) WHERE request_id = 'req-year-end'", Integer.class);
            assertThat(yearEndInDec31).isEqualTo(1);

            // 2) Retention cleanup while p_initial straddles cutoff (2026-12-28 - 30d = 2026-11-28):
            //    expired 2026-11-01 row inside p_initial MUST be purged while 2026-12-20 row stays intact!
            maintenance.dropExpiredPartitions(LocalDate.of(2026, 12, 28));
            Integer oldCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + partTable + " WHERE request_id = 'req-old-in-initial'", Integer.class);
            Integer recentCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + partTable + " WHERE request_id = 'req-recent-in-initial'", Integer.class);
            assertThat(oldCount).isEqualTo(0);
            assertThat(recentCount).isEqualTo(1);

            // 3) Once cutoff (2027-02-05 - 30d = 2027-01-06) passes p_initial & daily partitions, p_initial itself MUST be dropped!
            maintenance.dropExpiredPartitions(LocalDate.of(2027, 2, 5));
            List<String> afterDropNames = jdbcTemplate.queryForList(
                    "SELECT PARTITION_NAME FROM INFORMATION_SCHEMA.PARTITIONS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY PARTITION_ORDINAL_POSITION ASC",
                    String.class, partTable);
            assertThat(afterDropNames).doesNotContain("p_initial", "p_20261231", "p_20270102");
            assertThat(afterDropNames).contains("p_future");
        } finally {
            jdbcTemplate.execute("DROP TABLE IF EXISTS " + partTable);
        }
    }
}
