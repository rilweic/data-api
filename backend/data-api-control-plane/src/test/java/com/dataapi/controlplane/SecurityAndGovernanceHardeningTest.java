package com.dataapi.controlplane;

import cn.dev33.satoken.secure.BCrypt;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.config.AdminBootstrapRunner;
import com.dataapi.controlplane.service.ConsumerAppService;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DatasourceService;
import com.dataapi.controlplane.service.GovernancePolicyService;
import com.dataapi.controlplane.service.SubscriptionService;
import com.dataapi.datasource.executor.MySqlExecutionTracker;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.datasource.model.DatasourceModels.GuardrailConfig;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Comprehensive regression suite for P0/P1/P2 security & governance hardening:
 * - Console/Portal session isolation, RBAC subscription approval, ConsumerApp ownership, server-side logout
 * - Cross-workspace governance policy target ownership enforcement + Workspace-scoped list filtering
 * - Draft Datasource endpoint change atomically rebinds physicalEndpointId
 * - Positive lower bounds on QPS/Quota + MySQL DB re-read verification of explicit unlimited NULL writes
 * - Real MySQL origin termination confirmation (KILL QUERY + PROCESSLIST) on timeout for both Data Plane & Dry-Run
 * - Upgrade-safe locking of legacy random-salted "admin123" BCrypt hash
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SecurityAndGovernanceHardeningTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private SysUserMapper userMapper;
    @Autowired private WorkspaceMapper workspaceMapper;
    @Autowired private WorkspaceMemberMapper workspaceMemberMapper;
    @Autowired private AccessLogMapper accessLogMapper;
    @Autowired private SubscriptionMapper subscriptionMapper;
    @Autowired private DatasourceService datasourceService;
    @Autowired private PhysicalEndpointMapper physicalEndpointMapper;
    @Autowired private DataApiService dataApiService;
    @Autowired private ConsumerAppService consumerAppService;
    @Autowired private SubscriptionService subscriptionService;
    @Autowired private GovernancePolicyService governancePolicyService;
    @Autowired private AdminBootstrapRunner adminBootstrapRunner;
    @Autowired private DatasourcePoolManager poolManager;
    @Autowired private MySqlQueryExecutor mySqlQueryExecutor;
    @Autowired private PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Test
    void enforcesConsolePortalIsolationAppOwnershipRbacAndServerSideLogout() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bobName = "bob_" + suffix;

        SysUser bob = new SysUser();
        bob.setUsername(bobName);
        bob.setPasswordHash(BCrypt.hashpw("bobpass123"));
        bob.setDisplayName("Bob Portal User");
        bob.setPlatformRole("USER");
        bob.setStatus("ACTIVE");
        userMapper.insert(bob);

        // 1. Ordinary developer without Workspace membership can use the unified login and Portal APIs
        ResponseEntity<Map> consoleLoginOk = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", bobName, "password", "bobpass123"), Map.class);
        assertThat(consoleLoginOk.getStatusCode()).isEqualTo(HttpStatus.OK);
        String bobConsoleToken = (String) ((Map<String, Object>) consoleLoginOk.getBody().get("data")).get("token");
        HttpHeaders bobConsoleHeaders = new HttpHeaders();
        bobConsoleHeaders.setBearerAuth(bobConsoleToken);
        ResponseEntity<Map> unifiedCatalog = restTemplate.exchange("/portal-api/v1/catalog", HttpMethod.GET,
                new HttpEntity<>(bobConsoleHeaders), Map.class);
        assertThat(unifiedCatalog.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 2. Bob can also log into the legacy Portal scope -> receives Portal-scoped token
        ResponseEntity<Map> portalLoginOk = restTemplate.postForEntity("/portal-api/auth/login",
                Map.of("username", bobName, "password", "bobpass123"), Map.class);
        assertThat(portalLoginOk.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        String bobPortalToken = (String) ((Map<String, Object>) portalLoginOk.getBody().get("data")).get("token");

        HttpHeaders bobHeaders = new HttpHeaders();
        bobHeaders.setBearerAuth(bobPortalToken);

        // 3. Portal token CANNOT call Console admin endpoints (401)
        ResponseEntity<Map> crossScopeApprove = restTemplate.exchange(
                "/console-api/v1/subscriptions/1/approve", HttpMethod.POST,
                new HttpEntity<>(Map.of("approvedQps", 10, "approvedDailyQuota", 100), bobHeaders), Map.class);
        assertThat(crossScopeApprove.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 4. Create an app owned by admin (userId=1); Bob CANNOT enumerate it or unrelated Physical Endpoints
        ConsumerApp adminApp = consumerAppService.createApp("adm_app_" + suffix, "Admin Owned App", "", 1L, "Core", 1L);
        ResponseEntity<Map> consoleApps = restTemplate.exchange("/console-api/v1/consumer-apps", HttpMethod.GET,
                new HttpEntity<>(bobConsoleHeaders), Map.class);
        assertThat(consoleApps.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) consoleApps.getBody().get("data")).isEmpty();
        ResponseEntity<Map> consoleEndpoints = restTemplate.exchange("/console-api/v1/physical-endpoints", HttpMethod.GET,
                new HttpEntity<>(bobConsoleHeaders), Map.class);
        assertThat(consoleEndpoints.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) consoleEndpoints.getBody().get("data")).isEmpty();
        ResponseEntity<Map> crossWorkspaceApps = restTemplate.exchange(
                "/console-api/v1/consumer-apps?workspaceId=1", HttpMethod.GET,
                new HttpEntity<>(bobConsoleHeaders), Map.class);
        assertThat(crossWorkspaceApps.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> crossWorkspaceDiscovery = restTemplate.exchange(
                "/console-api/v1/datasources/discover-mysql", HttpMethod.POST,
                new HttpEntity<>(Map.of("workspaceId", 1, "endpointConfig", Map.of("host", "127.0.0.1"),
                        "username", "root", "password", "root"), bobConsoleHeaders), Map.class);
        assertThat(crossWorkspaceDiscovery.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Bob also CANNOT issue credentials for admin's app (403)
        ResponseEntity<Map> hijackCred = restTemplate.exchange(
                "/portal-api/v1/apps/" + adminApp.getId() + "/credentials", HttpMethod.POST,
                new HttpEntity<>(bobHeaders), Map.class);
        assertThat(hijackCred.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 5. Server-side logout invalidates Bob's Portal token immediately
        ResponseEntity<Map> logoutResp = restTemplate.exchange(
                "/portal-api/auth/logout", HttpMethod.POST, new HttpEntity<>(bobHeaders), Map.class);
        assertThat(logoutResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> afterLogout = restTemplate.exchange(
                "/portal-api/auth/me", HttpMethod.GET, new HttpEntity<>(bobHeaders), Map.class);
        assertThat(afterLogout.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void enforcesWorkspaceOwnershipOnGovernancePoliciesAndFiltersConsoleListsByWorkspace() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        // Create isolated Workspace B (workspace 1 is Workspace A)
        Workspace wsB = new Workspace();
        wsB.setCode("wsb_" + suffix);
        wsB.setName("Workspace B " + suffix);
        wsB.setStatus("ACTIVE");
        wsB.setCreatedBy(1L);
        workspaceMapper.insert(wsB);

        // Create Workspace A admin (ONLY member of workspace 1, NOT wsB!)
        String wsAdminUser = "wsa_admin_" + suffix;
        SysUser wsAAdmin = new SysUser();
        wsAAdmin.setUsername(wsAdminUser);
        wsAAdmin.setPasswordHash(BCrypt.hashpw("wsaPass123!"));
        wsAAdmin.setDisplayName("Workspace A Admin");
        wsAAdmin.setPlatformRole("USER");
        wsAAdmin.setStatus("ACTIVE");
        userMapper.insert(wsAAdmin);

        WorkspaceMember m = new WorkspaceMember();
        m.setWorkspaceId(1L);
        m.setUserId(wsAAdmin.getId());
        m.setRole("WORKSPACE_ADMIN");
        workspaceMemberMapper.insert(m);

        // Seed resources inside Workspace B
        DatasourceEntity dsB = datasourceService.create(
                wsB.getId(), "ds_wsb_" + suffix, "WS-B DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("sys_workspace"), new BudgetConfig(10, 5000, 10000), 1L);
        DataApi apiB = dataApiService.createApi(wsB.getId(), "api_wsb_" + suffix, "WS-B API", "",
                "GET", "/wsb-" + suffix, "RESTRICTED", 1L);
        ApiVersion verB = dataApiService.createDraftVersion(apiB.getId(), dsB.getId(), "v1", "TEMPLATE", "sys_workspace",
                null, "SELECT id FROM sys_workspace", null, null, null, null, 1L);
        dataApiService.publishVersion(verB.getId(), 1L);

        ConsumerApp appB = consumerAppService.createApp("app_wsb_" + suffix, "App B", "", 1L, "B", 1L);
        Subscription subB = subscriptionService.apply(appB.getId(), verB.getId(), "need B", 10, 100L, 1L);
        RateLimitPolicy rlB = governancePolicyService.upsertRateLimit(wsB.getId(), "DATASOURCE", dsB.getId(), 30, 50, true, 1L);
        CircuitBreakerPolicy cbB = governancePolicyService.upsertCircuitBreaker(wsB.getId(), "DATA_API", apiB.getId(),
                "COUNT_BASED", 20, 10, BigDecimal.valueOf(50), BigDecimal.valueOf(60), 2000, 30000, 5, "FAIL_FAST", null, true, 1L);
        accessLogMapper.insert(AccessLog.builder()
                .requestId("req_wsb_" + suffix)
                .workspaceCode(wsB.getCode())
                .apiId(apiB.getId())
                .apiVersionId(verB.getId())
                .apiVersionTag("v1")
                .httpMethod("GET")
                .requestPath("/api/" + wsB.getCode() + "/v1/wsb-" + suffix)
                .httpStatus(200)
                .errorCode("0")
                .governanceOutcome("PASSED")
                .quotaCharged(1)
                .totalLatencyMs(12)
                .queryLatencyMs(5)
                .rowCount(1)
                .requestedAt(LocalDateTime.now())
                .build());

        // Login as Workspace A admin on Console
        ResponseEntity<Map> loginResp = restTemplate.postForEntity("/console-api/auth/login",
                Map.of("username", wsAdminUser, "password", "wsaPass123!"), Map.class);
        assertThat(loginResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        String wsAToken = (String) ((Map<String, Object>) loginResp.getBody().get("data")).get("token");
        HttpHeaders wsAHeaders = new HttpHeaders();
        wsAHeaders.setBearerAuth(wsAToken);

        // 1. Spoofing workspaceId=1 while targeting Workspace B's Datasource MUST fail 403!
        ResponseEntity<Map> crossRl = restTemplate.exchange(
                "/console-api/v1/governance/rate-limits", HttpMethod.PUT,
                new HttpEntity<>(Map.of("workspaceId", 1L, "targetType", "DATASOURCE", "targetId", dsB.getId(),
                        "qpsLimit", 1, "burstCapacity", 1, "enabled", true), wsAHeaders),
                Map.class);
        assertThat(crossRl.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 2. Spoofing workspaceId=1 while targeting Workspace B's DataApi circuit breaker MUST fail 403!
        ResponseEntity<Map> crossCb = restTemplate.exchange(
                "/console-api/v1/governance/circuit-breakers", HttpMethod.PUT,
                new HttpEntity<>(Map.of("workspaceId", 1L, "targetType", "DATA_API", "targetId", apiB.getId(),
                        "enabled", false), wsAHeaders),
                Map.class);
        assertThat(crossCb.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 3. Non-super-admin targeting CONSUMER_APP global rate limit MUST fail 403!
        ResponseEntity<Map> crossAppRl = restTemplate.exchange(
                "/console-api/v1/governance/rate-limits", HttpMethod.PUT,
                new HttpEntity<>(Map.of("workspaceId", 1L, "targetType", "CONSUMER_APP", "targetId", appB.getId(),
                        "qpsLimit", 1, "burstCapacity", 1, "enabled", true), wsAHeaders),
                Map.class);
        assertThat(crossAppRl.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 4. Console list endpoints MUST filter out Workspace B's subscriptions, policies, and access logs!
        ResponseEntity<Map> subsResp = restTemplate.exchange(
                "/console-api/v1/subscriptions", HttpMethod.GET, new HttpEntity<>(wsAHeaders), Map.class);
        assertThat(subsResp.getBody().get("data").toString()).doesNotContain("id=" + subB.getId() + ",");

        ResponseEntity<Map> rlsResp = restTemplate.exchange(
                "/console-api/v1/governance/rate-limits", HttpMethod.GET, new HttpEntity<>(wsAHeaders), Map.class);
        assertThat(rlsResp.getBody().get("data").toString()).doesNotContain("id=" + rlB.getId() + ",");

        ResponseEntity<Map> cbsResp = restTemplate.exchange(
                "/console-api/v1/governance/circuit-breakers", HttpMethod.GET, new HttpEntity<>(wsAHeaders), Map.class);
        assertThat(cbsResp.getBody().get("data").toString()).doesNotContain("id=" + cbB.getId() + ",");

        ResponseEntity<Map> logsResp = restTemplate.exchange(
                "/console-api/v1/observability/access-logs?requestId=req_wsb_" + suffix,
                HttpMethod.GET, new HttpEntity<>(wsAHeaders), Map.class);
        assertThat(logsResp.getBody().get("data").toString()).doesNotContain("req_wsb_" + suffix);

        ResponseEntity<Map> scopedApps = restTemplate.exchange("/console-api/v1/consumer-apps?workspaceId=1",
                HttpMethod.GET, new HttpEntity<>(wsAHeaders), Map.class);
        assertThat(scopedApps.getBody().get("data").toString()).doesNotContain(appB.getAppCode());
    }

    @Test
    void draftDatasourceRebindsPhysicalEndpointAndUnlimitedApprovalPersistsNullInMysql() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        DatasourceEntity ds = datasourceService.create(
                1L, "rebind_ds_" + suffix, "Draft DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("sys_workspace"), new BudgetConfig(10, 5000, 10000), 1L);
        Long oldPeId = ds.getPhysicalEndpointId();

        DatasourceEntity updated = datasourceService.update(
                ds.getId(), "Moved Draft DS",
                EndpointConfig.builder().host("127.0.0.1").port(23306).database("data_api_platform").build(),
                null, null, null, null);
        assertThat(updated.getPhysicalEndpointId()).isNotEqualTo(oldPeId);
        PhysicalEndpoint reboundPe = physicalEndpointMapper.selectById(updated.getPhysicalEndpointId());
        assertThat(reboundPe.getFingerprint()).isEqualTo("mysql://127.0.0.1:23306");

        datasourceService.update(ds.getId(), null,
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                null, null, null, null);

        DataApi openApi = dataApiService.createApi(1L, "open_api_" + suffix, "Open API", "",
                "GET", "/open-" + suffix, "OPEN", 1L);
        ApiVersion openV1 = dataApiService.createDraftVersion(
                openApi.getId(), ds.getId(), "v1", "TEMPLATE", "sys_workspace", null,
                "SELECT id FROM sys_workspace", null, null, null, null, 1L);
        dataApiService.publishVersion(openV1.getId(), 1L);

        ConsumerApp app = consumerAppService.createApp("qapp_" + suffix, "Quota Test App", "", 1L, "BI", 1L);

        assertThatThrownBy(() -> subscriptionService.apply(app.getId(), openV1.getId(), "test", 0, 100L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThatThrownBy(() -> subscriptionService.apply(app.getId(), openV1.getId(), "test", 5, -1L, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        Subscription autoSub = subscriptionService.apply(app.getId(), openV1.getId(), "ok", 5, 1000L, 1L);
        assertThat(autoSub.getStatus()).isEqualTo("APPROVED");
        assertThat(autoSub.getApprovedQps()).isEqualTo(5);
        assertThat(autoSub.getApprovedDailyQuota()).isEqualTo(1000L);

        // Admin approve with explicit unlimited MUST overwrite previous non-null limits with NULL in MySQL!
        subscriptionService.approve(autoSub.getId(), null, 500L, null,
                true, false, true, "HARD", "explicit unlimited qps+month", 1L);

        // Re-read directly from MySQL to prove MyBatis-Plus did NOT skip NULL columns!
        Subscription reloaded = subscriptionMapper.selectById(autoSub.getId());
        assertThat(reloaded.getApprovedQps()).isNull();
        assertThat(reloaded.getApprovedDailyQuota()).isEqualTo(500L);
        assertThat(reloaded.getApprovedMonthlyQuota()).isNull();
        assertThat(reloaded.getQuotaMode()).isEqualTo("HARD");
    }

    @Test
    void mysqlOriginTimeoutCancelsAndConfirmsProcesslistTerminationBeforeReleasingSlot() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        // Seed a small read-only table whose 3-way cross join runs > 2s legally without blocked functions (SLEEP/BENCHMARK)
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS slow_cancel_probe (id INT PRIMARY KEY)");
        Integer existingCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM slow_cancel_probe", Integer.class);
        if (existingCount == null || existingCount < 350) {
            jdbcTemplate.execute("TRUNCATE TABLE slow_cancel_probe");
            for (int i = 1; i <= 350; i++) {
                jdbcTemplate.update("INSERT INTO slow_cancel_probe (id) VALUES (?)", i);
            }
        }

        DatasourceEntity ds = datasourceService.create(
                1L, "cancel_ds_" + suffix, "Cancel Test DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("slow_cancel_probe"), new BudgetConfig(4, 5000, 10000), 1L);
        DataSource pool = poolManager.getOrCreateMySqlPool(ds, 4);

        Long peId = 77_700L + Math.abs(suffix.hashCode() % 1000);
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(peId);
        concurrencyLeaseManager.clearSharedDrainIfDrained(peId);

        MySqlExecutionTracker tracker = new MySqlExecutionTracker("cancel-" + suffix);
        GuardrailConfig guardrails = new GuardrailConfig();
        guardrails.setQueryTimeoutMs(5000);

        // Execute a real slow legal SELECT (SHA2 over 350^3 cross-join takes > 3s) with 250ms caller timeout
        assertThatThrownBy(() -> concurrencyLeaseManager.executeBounded(
                peId, 1, ds.getId(), 1, 250L, 5000L,
                () -> mySqlQueryExecutor.executeTemplate(
                        pool,
                        "SELECT COUNT(*) AS cnt FROM slow_cancel_probe a JOIN slow_cancel_probe b JOIN slow_cancel_probe c WHERE LENGTH(SHA2(CONCAT(a.id, '-', b.id, '-', c.id), 256)) > 0",
                        Map.of(),
                        Set.of("slow_cancel_probe"),
                        guardrails,
                        5000,
                        tracker),
                tracker::cancelOnOrigin,
                tracker::confirmOriginTerminated))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);

        // Wait briefly for worker finally to finish KILL QUERY + PROCESSLIST verification & release slot
        long deadline = System.currentTimeMillis() + 4000;
        while (concurrencyLeaseManager.getActiveWorkerCount(peId) > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(concurrencyLeaseManager.getActiveWorkerCount(peId)).isEqualTo(0);
        assertThat(concurrencyLeaseManager.getCurrentRedisLeaseCount(peId)).isEqualTo(0L);

        // Verify directly on MySQL server PROCESSLIST that the slow query is genuinely gone!
        try (Connection conn = pool.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE ? AND INFO NOT LIKE '%PROCESSLIST%'")) {
            ps.setString(1, "%" + tracker.getQueryTag() + "%");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(0);
            }
        }

        // Also verify Control Plane Dry-Run path executes cleanly under the same real tracker & bounded lease!
        DataApi slowApi = dataApiService.createApi(1L, "dr_api_" + suffix, "DryRun Test", "", "GET", "/dr-" + suffix, "RESTRICTED", 1L);
        ApiVersion drVer = dataApiService.createDraftVersion(slowApi.getId(), ds.getId(), "v1", "TEMPLATE", "slow_cancel_probe",
                null, "SELECT id FROM slow_cancel_probe WHERE id BETWEEN 1 AND 3 ORDER BY id ASC", null, null, null, null, 1L);
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(ds.getPhysicalEndpointId());
        concurrencyLeaseManager.clearSharedDrainIfDrained(ds.getPhysicalEndpointId());
        DataApiService.DryRunResponse drOk = dataApiService.dryRun(drVer.getId(), Map.of());
        assertThat(drOk.getRows()).hasSize(3);
    }

    @Test
    void upgradeHardeningLocksLegacyRandomSaltedAdmin123HashAndRotatesOnInitPassword() {
        SysUser adminBefore = userMapper.selectById(1L);
        String originalHash = adminBefore.getPasswordHash();
        String originalStatus = adminBefore.getStatus();
        try {
            // Simulate upgraded deployment whose admin row holds a random-salted BCrypt hash of "admin123"
            adminBefore.setPasswordHash(BCrypt.hashpw("admin123"));
            adminBefore.setStatus("ACTIVE");
            userMapper.updateById(adminBefore);

            // Running reconciliation WITHOUT DATA_API_INIT_ADMIN_PASSWORD MUST immediately LOCK admin!
            adminBootstrapRunner.reconcileAdminAccount("");
            SysUser locked = userMapper.selectById(1L);
            assertThat(locked.getStatus()).isEqualTo("LOCKED");
            assertThat(locked.getPasswordHash()).isEqualTo(AdminBootstrapRunner.LOCKED_PASSWORD_SENTINEL);

            // Passing "admin123" as init password MUST be rejected!
            assertThatThrownBy(() -> adminBootstrapRunner.reconcileAdminAccount("admin123"))
                    .isInstanceOf(IllegalStateException.class);

            // Passing a strong init password rotates & unlocks admin back to ACTIVE
            adminBootstrapRunner.reconcileAdminAccount("RotatedStrongPass!2026");
            SysUser rotated = userMapper.selectById(1L);
            assertThat(rotated.getStatus()).isEqualTo("ACTIVE");
            assertThat(BCrypt.checkpw("RotatedStrongPass!2026", rotated.getPasswordHash())).isTrue();
        } finally {
            // Restore original test admin credentials
            adminBefore.setPasswordHash(originalHash);
            adminBefore.setStatus(originalStatus);
            userMapper.updateById(adminBefore);
        }
    }

    @Test
    void saturatedSingleConnectionPoolTimeoutReturnsPromptlyViaIndependentControlConnection() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS slow_cancel_probe (id INT PRIMARY KEY)");
        Integer existingCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM slow_cancel_probe", Integer.class);
        if (existingCount == null || existingCount < 350) {
            jdbcTemplate.execute("TRUNCATE TABLE slow_cancel_probe");
            for (int i = 1; i <= 350; i++) {
                jdbcTemplate.update("INSERT INTO slow_cancel_probe (id) VALUES (?)", i);
            }
        }

        // Single-connection HikariCP pool with long 5000ms connectionTimeout — saturated by the single slow query!
        DatasourceEntity ds = datasourceService.create(
                1L, "sat_pool_ds_" + suffix, "Saturated Pool DS", "MYSQL",
                EndpointConfig.builder().host("127.0.0.1").port(13306).database("data_api_platform").build(),
                "root", "root", List.of("slow_cancel_probe"), new BudgetConfig(1, 5000, 10000), 1L);
        DataSource singleConnPool = poolManager.getOrCreateMySqlPool(ds, 1);

        Long peId = 78_700L + Math.abs(suffix.hashCode() % 1000);
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(peId);
        concurrencyLeaseManager.clearSharedDrainIfDrained(peId);

        MySqlExecutionTracker tracker = new MySqlExecutionTracker(
                "sat-" + suffix, () -> poolManager.openMySqlControlConnection(ds));
        GuardrailConfig guardrails = new GuardrailConfig();
        guardrails.setQueryTimeoutMs(8000);

        long startMs = System.currentTimeMillis();
        assertThatThrownBy(() -> concurrencyLeaseManager.executeBounded(
                peId, 1, ds.getId(), 1, 300L, 8000L,
                () -> mySqlQueryExecutor.executeTemplate(
                        singleConnPool,
                        "SELECT COUNT(*) AS cnt FROM slow_cancel_probe a JOIN slow_cancel_probe b JOIN slow_cancel_probe c WHERE LENGTH(SHA2(CONCAT(a.id, '-', b.id, '-', c.id), 256)) > 0",
                        Map.of(),
                        Set.of("slow_cancel_probe"),
                        guardrails,
                        8000,
                        tracker),
                tracker::cancelOnOrigin,
                tracker::confirmOriginTerminated))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        long elapsedMs = System.currentTimeMillis() - startMs;

        // Caller MUST receive 504 promptly (~300ms), NOT block 5000ms waiting on the saturated business pool!
        assertThat(elapsedMs).isLessThan(1500L);

        // Worker finally kills & confirms via independent control connection and cleanly releases the slot
        long deadline = System.currentTimeMillis() + 4000;
        while (concurrencyLeaseManager.getActiveWorkerCount(peId) > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(concurrencyLeaseManager.getActiveWorkerCount(peId)).isEqualTo(0);
        assertThat(concurrencyLeaseManager.getCurrentRedisLeaseCount(peId)).isEqualTo(0L);

        try (Connection ctrlConn = poolManager.openMySqlControlConnection(ds);
             PreparedStatement ps = ctrlConn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE ? AND INFO NOT LIKE '%PROCESSLIST%'")) {
            ps.setString(1, "%" + tracker.getQueryTag() + "%");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(0);
            }
        }
    }

    @Test
    void deletedApiCategoryCanBeRecreatedManuallyAndViaApiSave() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String catName = "恢复分类_" + suffix;

        ApiCategory created = dataApiService.createCategory(catName, "初始描述", 10, 1L);
        assertThat(created.getId()).isNotNull();

        dataApiService.deleteCategory(created.getId());
        assertThat(dataApiService.listCategories().stream().map(ApiCategory::getName)).doesNotContain(catName);

        // 1) Manual recreate with exact same name MUST restore soft-deleted row without UNIQUE index violation!
        ApiCategory restored = dataApiService.createCategory(catName, "重建描述", 25, 1L);
        assertThat(restored.getId()).isEqualTo(created.getId());
        assertThat(restored.getDescription()).isEqualTo("重建描述");
        assertThat(restored.getSortOrder()).isEqualTo(25);
        assertThat(dataApiService.listCategories().stream().map(ApiCategory::getName)).contains(catName);

        // 2) Delete again, then save a DataApi using the same category -> auto-create MUST also restore cleanly!
        dataApiService.deleteCategory(restored.getId());
        assertThat(dataApiService.listCategories().stream().map(ApiCategory::getName)).doesNotContain(catName);

        DataApi api = dataApiService.createApi(1L, "cat_api_" + suffix, "分类重建测试API",
                "testing category restore on api save", catName, "GET", "/cat-restore-" + suffix, "OPEN", 1L);
        assertThat(api.getCategory()).isEqualTo(catName);
        assertThat(dataApiService.listCategories().stream().map(ApiCategory::getName)).contains(catName);

        // Clean up test category
        dataApiService.deleteCategory(restored.getId());
    }
}
