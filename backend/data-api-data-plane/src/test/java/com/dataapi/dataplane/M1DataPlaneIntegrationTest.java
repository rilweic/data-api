package com.dataapi.dataplane;

import com.dataapi.common.auth.HmacAuthUtil;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.dataplane.auth.M2MAuthService;
import com.dataapi.dataplane.observability.AsyncAccessLogWriter;
import com.dataapi.dataplane.sync.ContiguousWatermarkSyncManager;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import com.dataapi.domain.sync.MetadataSyncEvent;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.dataapi.governance.quota.SameSlotQuotaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full M1 + M2 End-to-End Data Plane Verification against real MySQL (13306) & Redis (6379):
 * 1) Cold-start consistent snapshot + gap catch-up + L1 cache + whitelist narrowing invalidation
 * 2) Version-scoped Subscription (v1 approved does NOT grant v2!)
 * 3) Pre-revocation Bearer JWT immediately fails with 401 AUTH_CREDENTIAL_REVOKED after credential revocation
 * 4) HMAC clock-ahead (+295s) Nonce stays stored ~600s via SET ... NX EXAT and blocks replay
 * 5) 429 Rate Limit does NOT burn Subscription daily Quota; Redis outage serves L1 cache & STATIC_JSON fallback
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
class M1DataPlaneIntegrationTest {

    @Autowired private ContiguousWatermarkSyncManager syncManager;
    @Autowired private TestRestTemplate restTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AesGcmCryptoService cryptoService;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    @Autowired private M2MAuthService authService;
    @Autowired private AsyncAccessLogWriter accessLogWriter;
    @Autowired private AccessLogMapper accessLogMapper;
    @Autowired private DatasourceMapper datasourceMapper;
    @Autowired private DataApiMapper dataApiMapper;
    @Autowired private ApiVersionMapper apiVersionMapper;
    @Autowired private ConsumerAppMapper consumerAppMapper;
    @Autowired private AppCredentialMapper appCredentialMapper;
    @Autowired private SubscriptionMapper subscriptionMapper;
    @Autowired private RateLimitPolicyMapper rateLimitPolicyMapper;
    @Autowired private CircuitBreakerPolicyMapper circuitBreakerPolicyMapper;
    @Autowired private MetadataSyncSequenceMapper sequenceMapper;
    @Autowired private MetadataChangeLogMapper changeLogMapper;
    @Autowired private ObjectMapper objectMapper;

    private long recordChange(String domain, Long targetId, String op) {
        long next = sequenceMapper.getCurrentVersionReadOnly() + 1;
        sequenceMapper.updateVersion(next);
        changeLogMapper.insert(MetadataChangeLog.builder()
                .version(next).domain(domain).targetId(targetId).operation(op).createdAt(LocalDateTime.now()).build());
        return next;
    }

    private void syncUpTo(long version, String domain, Long targetId, String op) throws Exception {
        syncManager.onPubSubMessage(objectMapper.writeValueAsString(
                MetadataSyncEvent.builder().version(version).domain(domain).targetId(targetId).operation(op).build()));
    }

    @Test
    void fullM1AndM2EndToEndFlow() throws Exception {
        assertThat(syncManager.isLeaseHealthy()).isTrue();
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS demo_orders_dp_test (" +
                "id BIGINT PRIMARY KEY, order_no VARCHAR(64), customer_mobile VARCHAR(32), amount DECIMAL(10,2), status VARCHAR(16))");
        jdbcTemplate.execute("TRUNCATE TABLE demo_orders_dp_test");
        jdbcTemplate.update("INSERT INTO demo_orders_dp_test (id, order_no, customer_mobile, amount, status) VALUES (1, 'ORD-001', '13812345678', 299.50, 'PAID')");
        jdbcTemplate.update("INSERT INTO demo_orders_dp_test (id, order_no, customer_mobile, amount, status) VALUES (2, 'ORD-002', '13900001111', 199.00, 'PAID')");

        // Setup Datasource + API + v1 + v2
        DatasourceEntity existingMysql = datasourceMapper.selectList(null).stream()
                .filter(d -> "MYSQL".equals(d.getType()) && d.getSecretCiphertext() != null)
                .findFirst().orElseThrow();
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(existingMysql.getPhysicalEndpointId());
        concurrencyLeaseManager.clearSharedDrainIfDrained(existingMysql.getPhysicalEndpointId());

        DatasourceEntity ds = new DatasourceEntity();
        ds.setWorkspaceId(1L);
        ds.setPhysicalEndpointId(existingMysql.getPhysicalEndpointId());
        ds.setCode("dp_ds_" + suffix);
        ds.setName("DP Test DS");
        ds.setType("MYSQL");
        ds.setEndpointConfig("{\"host\":\"127.0.0.1\",\"port\":13306,\"database\":\"data_api_platform\"}");
        ds.setUsername("root");
        ds.setSecretCiphertext(existingMysql.getSecretCiphertext());
        ds.setSecretKeyVersion("v1");
        ds.setAllowedDatasets("[\"demo_orders_dp_test\"]");
        ds.setBudgetConfig("{\"clusterMaxConcurrent\":20,\"connectTimeoutMs\":5000,\"queryTimeoutMs\":10000}");
        ds.setPolicyEpoch(1L);
        ds.setStatus("ENABLED");
        datasourceMapper.insert(ds);
        recordChange("DATASOURCE", ds.getId(), "UPSERT");

        DataApi api = new DataApi();
        api.setWorkspaceId(1L);
        api.setCode("dp_api_" + suffix);
        api.setName("DP Runtime API");
        api.setHttpMethod("GET");
        api.setApiPath("/dp-orders-" + suffix);
        api.setAccessLevel("RESTRICTED");
        api.setFirstPublishedAt(LocalDateTime.now());
        api.setDriftStatus("NORMAL");
        dataApiMapper.insert(api);

        ApiVersion ver1 = new ApiVersion();
        ver1.setApiId(api.getId());
        ver1.setDatasourceId(ds.getId());
        ver1.setVersionTag("v1");
        ver1.setStatus("PUBLISHED");
        ver1.setQueryMode("TEMPLATE");
        ver1.setDatasetName("demo_orders_dp_test");
        ver1.setReferencedDatasets("[\"demo_orders_dp_test\"]");
        ver1.setQueryTemplate("SELECT id, order_no, customer_mobile, amount FROM demo_orders_dp_test WHERE status = #{status} ORDER BY id ASC");
        ver1.setParamSchema("[{\"name\":\"status\",\"type\":\"STRING\",\"required\":true}]");
        ver1.setGuardrailConfig("{\"maxPageSize\":100,\"maxOffset\":1000,\"queryTimeoutMs\":5000}");
        ver1.setCacheConfig("{\"enabled\":true,\"l1Enabled\":true,\"l1TtlSeconds\":30,\"l2TtlSeconds\":60,\"staleTtlSeconds\":300,\"cacheHitCountsQuota\":true}");
        ver1.setCacheEpoch(1L);
        ver1.setMaskingRules("[{\"field\":\"customer_mobile\",\"strategy\":\"MOBILE_PHONE\"}]");
        ver1.setPublishedAt(LocalDateTime.now());
        apiVersionMapper.insert(ver1);
        recordChange("API_VERSION", ver1.getId(), "UPSERT");

        ApiVersion ver2 = new ApiVersion();
        ver2.setApiId(api.getId());
        ver2.setDatasourceId(ds.getId());
        ver2.setVersionTag("v2");
        ver2.setStatus("PUBLISHED");
        ver2.setQueryMode("TEMPLATE");
        ver2.setDatasetName("demo_orders_dp_test");
        ver2.setReferencedDatasets("[\"demo_orders_dp_test\"]");
        ver2.setQueryTemplate("SELECT id, order_no, customer_mobile, amount FROM demo_orders_dp_test WHERE status = #{status}");
        ver2.setGuardrailConfig("{\"maxPageSize\":100,\"maxOffset\":1000,\"queryTimeoutMs\":5000}");
        ver2.setCacheConfig("{\"enabled\":false}");
        ver2.setCacheEpoch(1L);
        ver2.setPublishedAt(LocalDateTime.now());
        apiVersionMapper.insert(ver2);
        recordChange("API_VERSION", ver2.getId(), "UPSERT");

        // Setup ConsumerApp + AppCredential + Version-Scoped Subscription (ONLY v1!)
        ConsumerApp app = new ConsumerApp();
        app.setAppCode("app_" + suffix);
        app.setName("Report App");
        app.setOwnerUserId(1L);
        app.setStatus("ACTIVE");
        consumerAppMapper.insert(app);
        recordChange("CONSUMER_APP", app.getId(), "UPSERT");

        String appKey = "ak_" + suffix;
        String rawSecret = "sk_secret_" + suffix;
        AppCredential cred = new AppCredential();
        cred.setAppId(app.getId());
        cred.setAppKey(appKey);
        cred.setAppSecretCiphertext(cryptoService.encrypt(rawSecret));
        cred.setSecretKeyVersion("v1");
        cred.setStatus("ACTIVE");
        appCredentialMapper.insert(cred);
        recordChange("CREDENTIAL", cred.getId(), "UPSERT");

        Subscription subV1 = new Subscription();
        subV1.setAppId(app.getId());
        subV1.setApiId(api.getId());
        subV1.setApiVersionId(ver1.getId());
        subV1.setVersionTag("v1");
        subV1.setStatus("APPROVED");
        subV1.setQuotaMode("SOFT");
        subV1.setApprovedQps(50);
        subV1.setApprovedDailyQuota(10L);
        subV1.setApprovedMonthlyQuota(100L);
        subscriptionMapper.insert(subV1);
        long latestVer = recordChange("SUBSCRIPTION", subV1.getId(), "UPSERT");

        // Deliver ONLY the latest version -> verifies contiguous gap catch-up across all 6 records!
        syncUpTo(latestVer, "SUBSCRIPTION", subV1.getId(), "UPSERT");
        assertThat(syncManager.currentSnapshot().getVersion()).isEqualTo(latestVer);

        // 1. Issue Bearer JWT via /oauth/token
        ResponseEntity<Map> tokResp = restTemplate.postForEntity("/oauth/token",
                Map.of("grantType", "client_credentials", "clientId", appKey, "clientSecret", rawSecret), Map.class);
        assertThat(tokResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        String jwt = (String) ((Map<String, Object>) tokResp.getBody().get("data")).get("access_token");

        HttpHeaders jwtHeaders = new HttpHeaders();
        jwtHeaders.setBearerAuth(jwt);

        // 2. Verify #5 (paramSchema validation BEFORE quota reserve) & #7 (MySQL template page 2 returns row 2!)
        String dayQuotaKeyInit = SameSlotQuotaService.dayKey(subV1.getId(), LocalDate.now(ZoneId.of("Asia/Shanghai")));
        ResponseEntity<ApiResponse> missingParamResp = restTemplate.exchange(
                "/api/default/v1/dp-orders-" + suffix, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(missingParamResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missingParamResp.getBody().getCode()).isEqualTo("PARAM_INVALID");
        assertThat(redisTemplate.opsForValue().get(dayQuotaKeyInit)).isNull(); // 400 MUST NOT burn quota!

        // Page 1 (pageSize=1) returns ORD-001; Page 2 (pageSize=1) returns ORD-002 (never repeats page 1!)
        String urlPage1 = "/api/default/v1/dp-orders-" + suffix + "?status=PAID&page=1&pageSize=1";
        String urlPage2 = "/api/default/v1/dp-orders-" + suffix + "?status=PAID&page=2&pageSize=1";
        ResponseEntity<ApiResponse> p1 = restTemplate.exchange(urlPage1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        ResponseEntity<ApiResponse> p2 = restTemplate.exchange(urlPage2, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(p1.getBody().getData().toString()).contains("ORD-001").doesNotContain("ORD-002");
        assertThat(p2.getBody().getData().toString()).contains("ORD-002").doesNotContain("ORD-001");

        // Call v1 with JWT -> 200 MISS + masked phone; 2nd call -> 200 HIT-L1
        String urlV1 = "/api/default/v1/dp-orders-" + suffix + "?status=PAID";
        ResponseEntity<ApiResponse> r1 = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r1.getHeaders().getFirst("X-DataApi-Cache")).isEqualTo("MISS");
        assertThat(r1.getBody().getData().toString()).contains("138****5678").doesNotContain("13812345678");

        ResponseEntity<ApiResponse> r2 = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r2.getHeaders().getFirst("X-DataApi-Cache")).isEqualTo("HIT-L1");
        assertThat(r2.getBody().getRequestId()).isEqualTo(r2.getHeaders().getFirst("X-Request-Id"));
        assertThat(r2.getBody().getRequestId()).isNotEqualTo(r1.getBody().getRequestId());

        // 3. Call v2 with the SAME JWT -> MUST fail 403 SUBSCRIPTION_VERSION_NOT_GRANTED (v1 never auto-grants v2!)
        String urlV2 = "/api/default/v2/dp-orders-" + suffix + "?status=PAID";
        ResponseEntity<ApiResponse> rV2 = restTemplate.exchange(urlV2, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(rV2.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rV2.getBody().getCode()).isEqualTo("SUBSCRIPTION_VERSION_NOT_GRANTED");

        // 4. HMAC clock-ahead (+295s) request -> succeeds, Nonce TTL >= 595s, replay blocked with 401 AUTH_REPLAY_DETECTED!
        long aheadTs = Instant.now().getEpochSecond() + 295L;
        String nonce = "nonce-" + UUID.randomUUID();
        String canonicalPath = "/api/default/v1/dp-orders-" + suffix;
        String canonical = HmacAuthUtil.canonicalPayload("GET", canonicalPath, Map.of("status", "PAID"), null, aheadTs, nonce);
        String sig = HmacAuthUtil.sign(rawSecret, canonical);

        HttpHeaders hmacHeaders = new HttpHeaders();
        hmacHeaders.set("X-App-Key", appKey);
        hmacHeaders.set("X-Timestamp", String.valueOf(aheadTs));
        hmacHeaders.set("X-Nonce", nonce);
        hmacHeaders.set("X-Signature", sig);

        ResponseEntity<ApiResponse> hmacOk = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(hmacHeaders), ApiResponse.class);
        assertThat(hmacOk.getStatusCode()).isEqualTo(HttpStatus.OK);

        Long nonceTtl = redisTemplate.getExpire("nonce:" + appKey + ":" + nonce);
        assertThat(nonceTtl).isNotNull().isGreaterThanOrEqualTo(590L);

        ResponseEntity<ApiResponse> hmacReplay = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(hmacHeaders), ApiResponse.class);
        assertThat(hmacReplay.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(hmacReplay.getBody().getCode()).isEqualTo("AUTH_REPLAY_DETECTED");

        // 5. Verify 429 Rate Limit does NOT burn Subscription daily Quota!
        String dayQuotaKey = SameSlotQuotaService.dayKey(subV1.getId(), LocalDate.now(ZoneId.of("Asia/Shanghai")));
        long usedBeforeRl = Long.parseLong(redisTemplate.opsForValue().get(dayQuotaKey));

        RateLimitPolicy tightApiRl = new RateLimitPolicy();
        tightApiRl.setWorkspaceId(1L);
        tightApiRl.setTargetType("DATA_API");
        tightApiRl.setTargetId(api.getId());
        tightApiRl.setQpsLimit(1);
        tightApiRl.setBurstCapacity(1);
        tightApiRl.setEnabled(1);
        rateLimitPolicyMapper.insert(tightApiRl);
        long vRl = recordChange("RATE_LIMIT", tightApiRl.getId(), "UPSERT");
        syncUpTo(vRl, "RATE_LIMIT", tightApiRl.getId(), "UPSERT");

        // Consume the 1 burst token then immediately trigger 429
        restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        ResponseEntity<ApiResponse> rl429 = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(rl429.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(rl429.getBody().getCode()).isEqualTo("RATE_LIMIT_EXCEEDED");
        long usedAfter429 = Long.parseLong(redisTemplate.opsForValue().get(dayQuotaKey));
        assertThat(usedAfter429).isEqualTo(usedBeforeRl + 1); // Only the 1st 200 counted; the 429 NEVER burned quota!

        // Wait 1.1s for QPS token refill, configure STATIC_JSON fallback, simulate Redis outage -> L1 HIT & uncached STATIC fallback!
        Thread.sleep(1100);
        CircuitBreakerPolicy staticFb = new CircuitBreakerPolicy();
        staticFb.setWorkspaceId(1L);
        staticFb.setTargetType("DATA_API");
        staticFb.setTargetId(api.getId());
        staticFb.setSlidingWindowType("COUNT_BASED");
        staticFb.setSlidingWindowSize(10);
        staticFb.setMinimumNumberOfCalls(5);
        staticFb.setFailureRateThreshold(BigDecimal.valueOf(50.0));
        staticFb.setWaitDurationInOpenMs(30000);
        staticFb.setPermittedCallsInHalfOpen(2);
        staticFb.setFallbackType("STATIC_JSON");
        staticFb.setFallbackPayload("[{\"fallback\":true}]");
        staticFb.setEnabled(1);
        circuitBreakerPolicyMapper.insert(staticFb);
        long vCb = recordChange("CIRCUIT_BREAKER", staticFb.getId(), "UPSERT");
        syncUpTo(vCb, "CIRCUIT_BREAKER", staticFb.getId(), "UPSERT");

        concurrencyLeaseManager.setSimulatedRedisOutage(true);
        try {
            // Cached query still hits L1 during Redis outage!
            ResponseEntity<ApiResponse> l1DuringOutage = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
            assertThat(l1DuringOutage.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(l1DuringOutage.getHeaders().getFirst("X-DataApi-Cache")).isEqualTo("HIT-L1");

            // Uncached origin query during Redis outage gets STATIC_JSON fallback (origin 40-concurrency ceiling untouched!)
            Thread.sleep(1100);
            String uncachedUrl = "/api/default/v1/dp-orders-" + suffix + "?status=UNPAID";
            ResponseEntity<ApiResponse> fbResp = restTemplate.exchange(uncachedUrl, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
            assertThat(fbResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(fbResp.getHeaders().getFirst("X-DataApi-Fallback")).isEqualTo("static");

            // Now DISABLE the circuit breaker policy (enabled=0) -> STATIC_JSON fallback MUST NOT turn errors into 200!
            staticFb.setEnabled(0);
            circuitBreakerPolicyMapper.updateById(staticFb);
            long vCbDisabled = recordChange("CIRCUIT_BREAKER", staticFb.getId(), "UPSERT");
            syncUpTo(vCbDisabled, "CIRCUIT_BREAKER", staticFb.getId(), "UPSERT");
            Thread.sleep(1100);
            ResponseEntity<ApiResponse> disabledFbResp = restTemplate.exchange(uncachedUrl, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
            assertThat(disabledFbResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(disabledFbResp.getHeaders().getFirst("X-DataApi-Fallback")).isNull();
        } finally {
            concurrencyLeaseManager.setSimulatedRedisOutage(false);
        }

        // 6. Narrowing whitelist invalidates L1 cache & blocks pre-cache with 400 DATASET_NOT_ALLOWED!
        Thread.sleep(1100);
        ds.setAllowedDatasets("[]");
        ds.setPolicyEpoch(2L);
        datasourceMapper.updateById(ds);
        long vNarrow = recordChange("DATASOURCE", ds.getId(), "UPSERT");
        syncUpTo(vNarrow, "DATASOURCE", ds.getId(), "UPSERT");

        ResponseEntity<ApiResponse> narrowedResp = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(narrowedResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(narrowedResp.getBody().getCode()).isEqualTo("DATASET_NOT_ALLOWED");

        // 7. Revoke AppCredential -> Pre-revocation unexpired JWT MUST immediately fail 401 AUTH_CREDENTIAL_REVOKED!
        cred.setStatus("REVOKED");
        appCredentialMapper.updateById(cred);
        long vRevoke = recordChange("CREDENTIAL", cred.getId(), "REVOKE");
        syncUpTo(vRevoke, "CREDENTIAL", cred.getId(), "REVOKE");

        ResponseEntity<ApiResponse> revokedResp = restTemplate.exchange(urlV1, HttpMethod.GET, new HttpEntity<>(jwtHeaders), ApiResponse.class);
        assertThat(revokedResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(revokedResp.getBody().getCode()).isEqualTo("AUTH_CREDENTIAL_REVOKED");

        // 8. Verify M3 Observability: async batch Access Log flushed to MySQL partition & /actuator/prometheus exposes metrics
        accessLogWriter.flushBatch();
        String firstRequestId = r1.getHeaders().getFirst("X-Request-Id");
        AccessLog logged = accessLogMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AccessLog>()
                        .eq(AccessLog::getRequestId, firstRequestId))
                .stream().findFirst().orElse(null);
        assertThat(logged).isNotNull();
        assertThat(logged.getGovernanceOutcome()).isEqualTo("PASSED");
        assertThat(logged.getQuotaCharged()).isEqualTo(1);

        ResponseEntity<String> prom = restTemplate.getForEntity("/actuator/prometheus", String.class);
        assertThat(prom.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prom.getBody()).contains("dataapi_requests_total");
    }

    @Test
    void deletingLastVersionAlsoRemovesApiFromSnapshot() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DataApi api = new DataApi();
        api.setWorkspaceId(1L);
        api.setCode("snapshot_cleanup_" + suffix);
        api.setName("Snapshot Cleanup API");
        api.setHttpMethod("GET");
        api.setApiPath("/snapshot-cleanup-" + suffix);
        api.setAccessLevel("RESTRICTED");
        api.setDriftStatus("NORMAL");
        dataApiMapper.insert(api);

        ApiVersion version = new ApiVersion();
        version.setApiId(api.getId());
        version.setDatasourceId(1L);
        version.setVersionTag("cleanup");
        version.setStatus("OFFLINE");
        version.setQueryMode("TEMPLATE");
        version.setDatasetName("workspace");
        version.setReferencedDatasets("[\"workspace\"]");
        version.setQueryTemplate("SELECT id FROM workspace");
        version.setGuardrailConfig("{}");
        version.setCacheConfig("{}");
        version.setCacheEpoch(1L);
        apiVersionMapper.insert(version);

        long upsert = recordChange("API_VERSION", version.getId(), "UPSERT");
        syncUpTo(upsert, "API_VERSION", version.getId(), "UPSERT");
        assertThat(syncManager.currentSnapshot().getApisById()).containsKey(api.getId());

        apiVersionMapper.deleteById(version.getId());
        dataApiMapper.deleteById(api.getId());
        long deletion = recordChange("API_VERSION", version.getId(), "DELETE");
        syncUpTo(deletion, "API_VERSION", version.getId(), "DELETE");

        assertThat(syncManager.currentSnapshot().getApiVersionsById()).doesNotContainKey(version.getId());
        assertThat(syncManager.currentSnapshot().getApisById()).doesNotContainKey(api.getId());
    }
}
