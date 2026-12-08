package com.dataapi.controlplane;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DatasourceService;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.MetadataChangeLog;
import com.dataapi.domain.mapper.MetadataChangeLogMapper;
import com.dataapi.domain.mapper.MetadataSyncSequenceMapper;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import org.apache.http.HttpHost;
import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NStringEntity;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M1 End-to-End Integration Test against real MySQL (127.0.0.1:13306), Redis (127.0.0.1:6379), and ES (127.0.0.1:9200).
 */
@SpringBootTest
class M1ControlPlaneIntegrationTest {

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private DataApiService dataApiService;

    @Autowired
    private TransactionalSyncPublisher syncPublisher;

    @Autowired
    private MetadataSyncSequenceMapper sequenceMapper;

    @Autowired
    private MetadataChangeLogMapper changeLogMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PhysicalConcurrencyLeaseManager concurrencyLeaseManager;

    @Test
    void transactionalSequenceHasNoGapsOnRollbackAndConcurrentCommits() throws Exception {
        long startVersion = sequenceMapper.getCurrentVersionReadOnly();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        // 1. Force a transaction rollback after allocating a version
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            syncPublisher.recordAndSchedulePublish("TEST_ROLLBACK", 999L, "UPSERT");
            throw new RuntimeException("simulated rollback");
        })).hasMessageContaining("simulated rollback");

        assertThat(sequenceMapper.getCurrentVersionReadOnly())
                .as("Rolled-back transaction must NOT advance sequence or leave a hole")
                .isEqualTo(startVersion);

        // 2. Run 8 concurrent committed transactions
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final long tid = 1000L + i;
            futures.add(pool.submit(() -> {
                gate.await();
                return tx.execute(status -> syncPublisher.recordAndSchedulePublish("PHYSICAL_ENDPOINT", tid, "UPSERT"));
            }));
        }
        gate.countDown();
        Set<Long> assigned = new TreeSet<>();
        for (Future<Long> f : futures) {
            assigned.add(f.get(15, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(assigned).hasSize(threads);
        List<MetadataChangeLog> logs = changeLogMapper.selectAfterVersion(startVersion);
        assertThat(logs).hasSize(threads);
        for (int i = 0; i < threads; i++) {
            assertThat(logs.get(i).getVersion()).isEqualTo(startVersion + 1 + i);
        }
    }

    @Test
    void mysqlAndEsPublishMaskedDryRunAndDatasourceScopeFreeze() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        // Seed isolated MySQL business table for Control Plane M1 verification (isolated from Data Plane tests)
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS demo_orders_cp_test (" +
                "id BIGINT PRIMARY KEY, order_no VARCHAR(64), customer_mobile VARCHAR(32), amount DECIMAL(10,2), status VARCHAR(16))");
        jdbcTemplate.execute("TRUNCATE TABLE demo_orders_cp_test");
        jdbcTemplate.update("INSERT INTO demo_orders_cp_test (id, order_no, customer_mobile, amount, status) VALUES (1, 'ORD-001', '13812345678', 299.50, 'PAID')");

        // Seed sample Elasticsearch index (ES 7.13.2 compatible)
        try (RestClient es = RestClient.builder(new HttpHost("127.0.0.1", 9200, "http")).build()) {
            Request putDoc = new Request("PUT", "/demo_orders_idx/_doc/1?refresh=true");
            putDoc.setEntity(new NStringEntity(
                    "{\"order_no\":\"ORD-ES-001\",\"customer_mobile\":\"13987654321\",\"amount\":520.0,\"status\":\"PAID\"}",
                    ContentType.APPLICATION_JSON));
            es.performRequest(putDoc);
        }

        // 1. Register MySQL Datasource with strict whitelist ["demo_orders_cp_test"]
        DatasourceEntity mysqlDs = datasourceService.create(
                1L, "mysql_demo_" + suffix, "MySQL Demo", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root",
                List.of("demo_orders_cp_test"),
                new BudgetConfig(20, 5000, 10000),
                1L);

        // 2. Create Data API + TEMPLATE version with MyBatis <if> + MOBILE_PHONE masking
        DataApi mysqlApi = dataApiService.createApi(
                1L, "orders_mysql_" + suffix, "MySQL Orders", "M1 MySQL API",
                "GET", "/orders/mysql-" + suffix, "RESTRICTED", 1L);

        ApiVersion mysqlV1 = dataApiService.createDraftVersion(
                mysqlApi.getId(), mysqlDs.getId(), "v1", "TEMPLATE", "demo_orders_cp_test",
                null,
                "SELECT id, order_no, customer_mobile, amount, status FROM demo_orders_cp_test WHERE 1=1 <if test=\"status != null\">AND status = #{status}</if>",
                null, null,
                "{\"enabled\":true,\"l1Enabled\":true,\"l1TtlSeconds\":30,\"l2TtlSeconds\":60,\"staleTtlSeconds\":300,\"cacheHitCountsQuota\":true,\"staleCacheCountsQuota\":false}",
                "[{\"field\":\"customer_mobile\",\"strategy\":\"MOBILE_PHONE\"}]",
                1L);

        // 3. Dry-Run returns masked mobile + diagnostics (ZERO raw PII!)
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(mysqlDs.getPhysicalEndpointId());
        concurrencyLeaseManager.clearSharedDrainIfDrained(mysqlDs.getPhysicalEndpointId());
        DataApiService.DryRunResponse mysqlDryRun = dataApiService.dryRun(mysqlV1.getId(), Map.of("status", "PAID"));
        assertThat(mysqlDryRun.getRows()).hasSize(1);
        assertThat(mysqlDryRun.getRows().get(0).get("customer_mobile")).isEqualTo("138****5678");
        assertThat(mysqlDryRun.getMaskingDiagnostics()).hasSize(1);
        assertThat(mysqlDryRun.getMaskingDiagnostics().get(0).getMatchedRows()).isEqualTo(1);

        // 4. Publish MySQL v1 (freezes route & datasource data-scope)
        ApiVersion publishedMysql = dataApiService.publishVersion(mysqlV1.getId(), 1L);
        assertThat(publishedMysql.getStatus()).isEqualTo("PUBLISHED");

        // 5. Verify route identity is frozen after first publish
        assertThatThrownBy(() -> dataApiService.updateApiMetadata(mysqlApi.getId(), null, null, "POST", "/changed"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION);

        // 6. Verify Datasource data-scope freeze: changing database OR expanding whitelist MUST fail!
        assertThatThrownBy(() -> datasourceService.update(
                mysqlDs.getId(), null,
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("other_db").build(),
                null, null, null, null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION);

        assertThatThrownBy(() -> datasourceService.update(
                mysqlDs.getId(), null, null, null, null,
                List.of("demo_orders_cp_test", "sys_user"), null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION);

        // 7. Narrowing whitelist is allowed and increments policyEpoch (1 -> 2)
        DatasourceEntity narrowed = datasourceService.update(
                mysqlDs.getId(), null, null, null, null, List.of(), null);
        assertThat(narrowed.getPolicyEpoch()).isEqualTo(2L);

        // 8. Register ES Datasource & verify ES v1 masked Dry-Run + Publish
        DatasourceEntity esDs = datasourceService.create(
                1L, "es_demo_" + suffix, "ES Demo", "ELASTICSEARCH",
                EndpointConfig.builder().nodes(List.of("http://127.0.0.1:9200")).scheme("http").build(),
                null, null,
                List.of("demo_orders_idx"),
                new BudgetConfig(20, 5000, 10000),
                1L);

        DataApi esApi = dataApiService.createApi(
                1L, "orders_es_" + suffix, "ES Orders", "M1 ES API",
                "POST", "/orders/es-" + suffix, "RESTRICTED", 1L);

        ApiVersion esV1 = dataApiService.createDraftVersion(
                esApi.getId(), esDs.getId(), "v1", "TEMPLATE", "demo_orders_idx",
                null,
                "{\"size\": 10, \"query\": {\"term\": {\"status.keyword\": #{status}}}}",
                null, null, null,
                "[{\"field\":\"customer_mobile\",\"strategy\":\"MOBILE_PHONE\"}]",
                1L);

        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(esDs.getPhysicalEndpointId());
        concurrencyLeaseManager.clearSharedDrainIfDrained(esDs.getPhysicalEndpointId());
        DataApiService.DryRunResponse esDryRun = dataApiService.dryRun(esV1.getId(), Map.of("status", "PAID"));
        assertThat(esDryRun.getRows()).hasSize(1);
        assertThat(esDryRun.getRows().get(0).get("customer_mobile")).isEqualTo("139****4321");
        assertThat(dataApiService.publishVersion(esV1.getId(), 1L).getStatus()).isEqualTo("PUBLISHED");
    }
}
