package com.dataapi.controlplane;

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
                    null, null, null, null, 1L);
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

            // 3. Export OpenAPI 3.0.3 JSON & multi-language snippets
            OpenApiExportService.ApiDocBundle doc = openApiExportService.generateForVersion(v1.getId(), "http://127.0.0.1:8081");
            assertThat(doc.getOpenApiJson()).contains("\"openapi\" : \"3.0.3\"").contains("/api/default/v1/drift-" + suffix);
            assertThat(doc.getCodeSnippets()).containsKeys("curl", "python", "java");
            assertThat(doc.getCodeSnippets().get("curl")).contains("/oauth/token");
            assertThat(doc.getCodeSnippets().get("python")).contains("X-Signature");
        } finally {
            jdbcTemplate.execute("DROP TABLE IF EXISTS " + tableName);
        }
    }
}
