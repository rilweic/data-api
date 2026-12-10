package com.dataapi.controlplane;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.service.AccessLogPartitionMaintenance;
import com.dataapi.controlplane.service.ConsumerAppService;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DatasourceService;
import com.dataapi.controlplane.service.SchemaDriftService;
import com.dataapi.controlplane.service.SubscriptionService;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class VersionLifecycleTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private DataApiService dataApiService;
    @Autowired private DatasourceService datasourceService;
    @Autowired private ConsumerAppService consumerAppService;
    @Autowired private SubscriptionService subscriptionService;
    @Autowired private SchemaDriftService schemaDriftService;
    @Autowired private AccessLogPartitionMaintenance partitionMaintenance;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private TransactionalSyncPublisher syncPublisher;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void draftsRemainEditableAndPublishedVersionsFollowLifecycle() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DatasourceEntity datasource = datasourceService.create(1L, "lifecycle_ds_" + suffix, "Lifecycle DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("workspace"), new BudgetConfig(), 1L);
        DataApi api = dataApiService.createApi(1L, "lifecycle_api_" + suffix, "Lifecycle API", "",
                "GET", "/lifecycle-" + suffix, "RESTRICTED", 1L);

        assertThatThrownBy(() -> dataApiService.createDraftVersion(api.getId(), datasource.getId(), "bad", "TEMPLATE",
                "workspace", null, "SELECT id FROM workspace", null, null, null, "{bad", 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        ApiVersion draft = dataApiService.createDraftVersion(api.getId(), datasource.getId(), "v1", "TEMPLATE",
                "workspace", null, "SELECT id FROM workspace", null,
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}", null, null,
                "[{\"field\":\"code\",\"strategy\":\"FULL_MASK\"}]", 1L);
        ApiVersion updated = dataApiService.updateDraftVersion(draft.getId(), datasource.getId(), "v1", "TEMPLATE",
                "workspace", null, "SELECT id, code FROM workspace", null,
                draft.getResponseSchema(), null, null, draft.getMaskingRules());
        assertThat(updated.getQueryTemplate()).contains("code");

        dataApiService.publishVersion(draft.getId(), 1L);
        assertThatThrownBy(() -> dataApiService.updateDraftVersion(draft.getId(), datasource.getId(), "v2", "TEMPLATE",
                "workspace", null, "SELECT id FROM workspace", null, null, null, null, null))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION);

        long epoch = draft.getCacheEpoch();
        assertThat(dataApiService.clearVersionCache(draft.getId()).getCacheEpoch()).isEqualTo(epoch + 1);
        assertThat(dataApiService.changeVersionStatus(draft.getId(), "DEPRECATED").getStatus()).isEqualTo("DEPRECATED");
        assertThat(dataApiService.changeVersionStatus(draft.getId(), "OFFLINE").getStatus()).isEqualTo("OFFLINE");
        assertThatThrownBy(() -> datasourceService.update(datasource.getId(), null, null, null, null,
                List.of("workspace", "data_api"), null))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION);
        assertThat(dataApiService.changeVersionStatus(draft.getId(), "PUBLISHED").getStatus()).isEqualTo("PUBLISHED");

        ConsumerApp app = consumerAppService.createApp("lifecycle_app_" + suffix, "Lifecycle App", "", 1L, "Test", 1L);
        Subscription pending = subscriptionService.apply(app.getId(), draft.getId(), "test", 5, 100L, 1L);
        assertThat(subscriptionService.reject(pending.getId(), "not approved", 1L).getStatus()).isEqualTo("REJECTED");
        assertThatThrownBy(() -> subscriptionService.apply(app.getId(), draft.getId(), "duplicate", 5, 100L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
    }

    @Test
    void cacheClearAndOfflineTransitionPreserveBothUpdates() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DatasourceEntity datasource = datasourceService.create(1L, "concurrent_ds_" + suffix, "Concurrent DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("workspace"), new BudgetConfig(), 1L);
        DataApi api = dataApiService.createApi(1L, "concurrent_api_" + suffix, "Concurrent API", "",
                "GET", "/concurrent-" + suffix, "RESTRICTED", 1L);
        ApiVersion version = dataApiService.createDraftVersion(api.getId(), datasource.getId(), "v1", "TEMPLATE",
                "workspace", null, "SELECT id FROM workspace", null, null, null, null, null, 1L);
        dataApiService.publishVersion(version.getId(), 1L);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<?> clearing = executor.submit(() -> {
                start.await();
                return dataApiService.clearVersionCache(version.getId());
            });
            Future<?> offlining = executor.submit(() -> {
                start.await();
                return dataApiService.changeVersionStatus(version.getId(), "OFFLINE");
            });
            start.countDown();
            clearing.get();
            offlining.get();
        } finally {
            executor.shutdownNow();
        }

        Map<String, Object> stored = jdbcTemplate.queryForMap(
                "SELECT status, cache_epoch FROM api_version WHERE id = ?", version.getId());
        assertThat(stored.get("status")).isEqualTo("OFFLINE");
        assertThat(((Number) stored.get("cache_epoch")).longValue()).isEqualTo(3L);
    }

    @Test
    void apiSaveAndPortalCatalogUseCanonicalCategoryName() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String canonical = "Orders_" + suffix;
        dataApiService.createCategory(canonical, "canonical category", 100, 1L);
        DatasourceEntity datasource = datasourceService.create(1L, "category_ds_" + suffix, "Category DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("workspace"), new BudgetConfig(), 1L);
        DataApi api = dataApiService.createApi(1L, "category_api_" + suffix, "Category API", "",
                canonical.toLowerCase(Locale.ROOT), "GET", "/category-" + suffix, "OPEN", 1L);
        assertThat(api.getCategory()).isEqualTo(canonical);
        ApiVersion version = dataApiService.createDraftVersion(api.getId(), datasource.getId(), "v1", "TEMPLATE",
                "workspace", null, "SELECT id FROM workspace", null, null, null, null, null, 1L);
        dataApiService.publishVersion(version.getId(), 1L);

        jdbcTemplate.update("UPDATE data_api SET category = ? WHERE id = ?", canonical.toLowerCase(Locale.ROOT), api.getId());
        ResponseEntity<Map> login = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", "admin", "password", "test-admin-password-123"), Map.class);
        String token = (String) ((Map<String, Object>) login.getBody().get("data")).get("token");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<Map> categories = restTemplate.exchange("/portal-api/v1/catalog/categories", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) categories.getBody().get("data");
        List<Map<String, Object>> matched = rows.stream()
                .filter(row -> canonical.equalsIgnoreCase(String.valueOf(row.get("name")))).toList();
        assertThat(matched).hasSize(1);
        assertThat(matched.get(0).get("name")).isEqualTo(canonical);
        assertThat(((Number) matched.get(0).get("count")).longValue()).isEqualTo(1L);
    }

    @Test
    void sameInstanceCrossDatabaseJoinUsesExactQualifiedWhitelist() {
        jdbcTemplate.execute("CREATE DATABASE IF NOT EXISTS data_api_join_aux");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS join_orders_probe (id BIGINT PRIMARY KEY, customer_id BIGINT, status VARCHAR(16))");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS data_api_join_aux.join_customers_probe (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        jdbcTemplate.execute("TRUNCATE TABLE join_orders_probe");
        jdbcTemplate.execute("TRUNCATE TABLE data_api_join_aux.join_customers_probe");
        jdbcTemplate.update("INSERT INTO join_orders_probe (id, customer_id, status) VALUES (1, 7, 'PAID')");
        jdbcTemplate.update("INSERT INTO data_api_join_aux.join_customers_probe (id, name) VALUES (7, 'Cross Schema Customer')");

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DatasourceEntity datasource = datasourceService.create(1L, "cross_schema_ds_" + suffix, "Cross Schema DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("join_orders_probe", "data_api_join_aux.join_customers_probe"), new BudgetConfig(), 1L);
        DataApi api = dataApiService.createApi(1L, "cross_schema_api_" + suffix, "Cross Schema API", "",
                "GET", "/cross-schema-" + suffix, "RESTRICTED", 1L);
        ApiVersion version = dataApiService.createDraftVersion(api.getId(), datasource.getId(), "v1", "TEMPLATE",
                "join_orders_probe", null,
                "SELECT o.id, c.name AS customerName FROM join_orders_probe o " +
                        "JOIN data_api_join_aux.join_customers_probe c ON o.customer_id = c.id WHERE o.status = #{status}",
                null, null, null, null, null, 1L);

        DataApiService.DryRunResponse dryRun = dataApiService.dryRun(version.getId(), Map.of("status", "PAID"));
        assertThat(dryRun.getRows()).hasSize(1);
        assertThat(dryRun.getRows().get(0).get("customerName")).isEqualTo("Cross Schema Customer");
        ApiVersion published = dataApiService.publishVersion(version.getId(), 1L);
        assertThat(published.getReferencedDatasets()).contains("data_api_join_aux.join_customers_probe");
        assertThat(schemaDriftService.syncAndDetectDrift(datasource.getId()).getSyncedDatasets()).isEqualTo(2);
    }

    @Test
    void categoryReorderPersistsCompleteOrder() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        dataApiService.createCategory("Orders_A_" + suffix, "first", 100, 1L);
        dataApiService.createCategory("Orders_B_" + suffix, "second", 100, 1L);
        List<Long> originalIds = dataApiService.listCategories().stream().map(ApiCategory::getId).toList();
        List<Long> reversedIds = new java.util.ArrayList<>(originalIds);
        java.util.Collections.reverse(reversedIds);
        try {
            ResponseEntity<Map> login = restTemplate.postForEntity("/console-api/auth/login",
                    Map.of("username", "admin", "password", "test-admin-password-123"), Map.class);
            String token = (String) ((Map<String, Object>) login.getBody().get("data")).get("token");
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(token);
            ResponseEntity<Map> response = restTemplate.exchange("/console-api/v1/api-categories/order", HttpMethod.PUT,
                    new HttpEntity<>(Map.of("orderedIds", reversedIds), headers), Map.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("data");
            assertThat(rows.get(0).get("id")).isEqualTo(reversedIds.get(0).intValue());
            assertThat(rows.get(0).get("sortOrder")).isEqualTo(10);
            assertThat(rows.get(1).get("sortOrder")).isEqualTo(20);
        } finally {
            dataApiService.reorderCategories(originalIds);
        }
    }

    @Test
    void batchUpdateCategoryUsesCanonicalNameForAllSelectedApis() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String canonical = "Orders_" + suffix;
        dataApiService.createCategory(canonical, "batch category", 100, 1L);
        DataApi first = dataApiService.createApi(1L, "batch_api_a_" + suffix, "Batch A", "",
                "GET", "/batch-a-" + suffix, "RESTRICTED", 1L);
        DataApi second = dataApiService.createApi(1L, "batch_api_b_" + suffix, "Batch B", "",
                "GET", "/batch-b-" + suffix, "RESTRICTED", 1L);

        ResponseEntity<Map> login = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", "admin", "password", "test-admin-password-123"), Map.class);
        String token = (String) ((Map<String, Object>) login.getBody().get("data")).get("token");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<Map> response = restTemplate.exchange("/console-api/v1/apis/batch-category", HttpMethod.PUT,
                new HttpEntity<>(Map.of("workspaceId", 1, "apiIds", List.of(first.getId(), second.getId()),
                        "category", canonical.toLowerCase(Locale.ROOT)), headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) response.getBody().get("data")).hasSize(2);
        assertThat(jdbcTemplate.queryForObject("SELECT category FROM data_api WHERE id = ?", String.class, first.getId()))
                .isEqualTo(canonical);
        assertThat(jdbcTemplate.queryForObject("SELECT category FROM data_api WHERE id = ?", String.class, second.getId()))
                .isEqualTo(canonical);
    }

    @Test
    void mysqlMetadataDiscoveryListsDatabasesAndDatasetsOverHttp() {
        ResponseEntity<Map> login = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", "admin", "password", "test-admin-password-123"), Map.class);
        String token = (String) ((Map<String, Object>) login.getBody().get("data")).get("token");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        Map<String, Object> request = Map.of(
                "workspaceId", 1L,
                "endpointConfig", Map.of("host", "127.0.0.1", "port", 13306, "database", "data_api_platform"),
                "username", "root",
                "password", "root");
        ResponseEntity<Map> response = restTemplate.exchange("/console-api/v1/datasources/discover-mysql",
                HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        assertThat((List<String>) data.get("databases")).contains("data_api_platform");
        List<Map<String, Object>> datasets = (List<Map<String, Object>>) data.get("datasets");
        assertThat(datasets).anySatisfy(dataset -> {
            assertThat(dataset.get("datasetName")).isEqualTo("workspace");
            assertThat(dataset.get("datasetType")).isEqualTo("TABLE");
        });

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DatasourceEntity saved = datasourceService.create(1L, "discovery_guard_" + suffix, "Discovery Guard", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("workspace"), new BudgetConfig(), 1L);
        Map<String, Object> storedCredentialRequest = Map.of(
                "datasourceId", saved.getId(),
                "endpointConfig", Map.of("database", "data_api_platform"));
        ResponseEntity<Map> storedCredentialResponse = restTemplate.exchange(
                "/console-api/v1/datasources/discover-mysql", HttpMethod.POST,
                new HttpEntity<>(storedCredentialRequest, headers), Map.class);
        assertThat(storedCredentialResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> overrideRequest = Map.of(
                "datasourceId", saved.getId(),
                "endpointConfig", Map.of("host", "evil.example.com", "port", 13306, "database", "data_api_platform"));
        ResponseEntity<Map> overrideResponse = restTemplate.exchange(
                "/console-api/v1/datasources/discover-mysql", HttpMethod.POST,
                new HttpEntity<>(overrideRequest, headers), Map.class);
        assertThat(overrideResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsCrossSchemaReferenceOutsideDatasourceWhitelist() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DatasourceEntity datasource = datasourceService.create(1L, "restricted_join_ds_" + suffix,
                "Restricted Join DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("join_orders_probe"), new BudgetConfig(), 1L);
        DataApi api = dataApiService.createApi(1L, "restricted_join_api_" + suffix, "Restricted Join API", "",
                "GET", "/restricted-join-" + suffix, "RESTRICTED", 1L);

        assertThatThrownBy(() -> dataApiService.createDraftVersion(api.getId(), datasource.getId(), "v1", "TEMPLATE",
                "join_orders_probe", null,
                "SELECT c.id FROM data_api_join_aux.join_customers_probe c", null, null, null, null, null, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ErrorCode.DATASET_NOT_ALLOWED);
    }

    @Test
    void accessLogPartitionPrecreateIsEffectiveAndIdempotent() {
        partitionMaintenance.precreatePartitions();
        partitionMaintenance.precreatePartitions();
        partitionMaintenance.precreatePartitions(LocalDate.of(2026, 12, 30));
        partitionMaintenance.precreatePartitions(LocalDate.of(2027, 1, 2));
        partitionMaintenance.dropExpiredPartitions();
        String tomorrowPartition = "p_" + LocalDate.now().plusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE);
        List<String> partitions = jdbcTemplate.queryForList("""
                SELECT PARTITION_NAME FROM INFORMATION_SCHEMA.PARTITIONS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'access_log'
                """, String.class);
        assertThat(partitions).contains(tomorrowPartition, "p_20270103");
    }

    @Test
    void workspaceUserAndMemberManagementWorksOverHttp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<Map> login = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", "admin", "password", "test-admin-password-123"), Map.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = (String) ((Map<String, Object>) login.getBody().get("data")).get("token");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        ResponseEntity<Map> workspaceResponse = restTemplate.exchange("/console-api/v1/workspaces", HttpMethod.POST,
                new HttpEntity<>(Map.of("code", "http_" + suffix, "name", "HTTP Workspace"), headers), Map.class);
        assertThat(workspaceResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        Number workspaceId = (Number) ((Map<String, Object>) workspaceResponse.getBody().get("data")).get("id");

        String username = "member_" + suffix;
        ResponseEntity<Map> userResponse = restTemplate.exchange("/console-api/v1/users", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", username, "password", "member-pass-123",
                        "displayName", "HTTP Member"), headers), Map.class);
        assertThat(userResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        Number userId = (Number) ((Map<String, Object>) userResponse.getBody().get("data")).get("id");

        ResponseEntity<Map> memberResponse = restTemplate.exchange(
                "/console-api/v1/workspaces/" + workspaceId + "/members", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", username, "role", "API_DEVELOPER"), headers), Map.class);
        assertThat(memberResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> members = restTemplate.exchange(
                "/console-api/v1/workspaces/" + workspaceId + "/members", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertThat(members.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(members.getBody().get("data").toString()).contains(username).contains("API_DEVELOPER");

        ResponseEntity<Map> removed = restTemplate.exchange(
                "/console-api/v1/workspaces/" + workspaceId + "/members/" + userId, HttpMethod.DELETE,
                new HttpEntity<>(headers), Map.class);
        assertThat(removed.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> restored = restTemplate.exchange(
                "/console-api/v1/workspaces/" + workspaceId + "/members", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", username, "role", "VIEWER"), headers), Map.class);
        assertThat(restored.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) restored.getBody().get("data")).get("deleted")).isEqualTo(0);

        ResponseEntity<Map> afterRestore = restTemplate.exchange(
                "/console-api/v1/workspaces/" + workspaceId + "/members", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertThat(afterRestore.getBody().get("data").toString()).contains(username).contains("VIEWER");
    }

    @AfterEach
    void cleanupSyntheticMarketplaceData() {
        new TransactionTemplate(transactionManager).executeWithoutResult(
                status -> cleanupSyntheticMarketplaceDataInTransaction());
    }

    private void cleanupSyntheticMarketplaceDataInTransaction() {
        List<Long> apiIds = jdbcTemplate.queryForList("""
                SELECT id FROM data_api
                WHERE code LIKE 'lifecycle\\_api\\_%'
                   OR code LIKE 'concurrent\\_api\\_%'
                   OR code LIKE 'category\\_api\\_%'
                   OR code LIKE 'batch\\_api\\_%'
                   OR code LIKE 'cross\\_schema\\_api\\_%'
                """, Long.class);
        for (Long apiId : apiIds) {
            jdbcTemplate.update("UPDATE data_api SET deleted = 1 WHERE id = ?", apiId);
            List<Long> versionIds = jdbcTemplate.queryForList(
                    "SELECT id FROM api_version WHERE api_id = ?", Long.class, apiId);
            for (Long versionId : versionIds) {
                jdbcTemplate.update("UPDATE api_version SET deleted = 1 WHERE id = ?", versionId);
                syncPublisher.recordAndSchedulePublish("API_VERSION", versionId, "DELETE");
            }
        }

        List<Long> datasourceIds = jdbcTemplate.queryForList("""
                SELECT id FROM datasource
                WHERE code LIKE 'lifecycle\\_ds\\_%'
                   OR code LIKE 'concurrent\\_ds\\_%'
                   OR code LIKE 'category\\_ds\\_%'
                   OR code LIKE 'cross\\_schema\\_ds\\_%'
                """, Long.class);
        for (Long datasourceId : datasourceIds) {
            jdbcTemplate.update("UPDATE datasource SET deleted = 1 WHERE id = ?", datasourceId);
            syncPublisher.recordAndSchedulePublish("DATASOURCE", datasourceId, "DELETE");
        }
        jdbcTemplate.update("UPDATE api_category SET deleted = 1 WHERE name LIKE 'Orders\\_%'");
    }
}
