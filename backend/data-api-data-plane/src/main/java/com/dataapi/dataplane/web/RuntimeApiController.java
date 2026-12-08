package com.dataapi.dataplane.web;

import com.dataapi.common.auth.HmacAuthUtil;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.DatasourceConnectivityException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.masking.MaskingRuleValidator;
import com.dataapi.common.masking.MaskingService;
import com.dataapi.common.masking.MaskingService.MaskingResult;
import com.dataapi.common.masking.MaskingService.MaskingRule;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.common.validation.ParamSchemaValidator;
import com.dataapi.dataplane.auth.M2MAuthService;
import com.dataapi.dataplane.auth.M2MAuthService.AuthContext;
import com.dataapi.dataplane.observability.AsyncAccessLogWriter;
import com.dataapi.dataplane.observability.RuntimeMetricsRecorder;
import com.dataapi.dataplane.sync.ContiguousWatermarkSyncManager;
import com.dataapi.dataplane.sync.DataPlaneNodeHeartbeat;
import com.dataapi.datasource.executor.ElasticsearchQueryExecutor;
import com.dataapi.datasource.executor.MySqlExecutionTracker;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.model.DatasourceModels.*;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.sync.RuntimeSnapshot;
import com.dataapi.governance.cache.L2ResponseCacheService;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.dataapi.governance.quota.SameSlotQuotaService;
import com.dataapi.governance.quota.SameSlotQuotaService.QuotaReservation;
import com.dataapi.governance.ratelimit.DistributedRateLimitService;
import com.dataapi.governance.ratelimit.DistributedRateLimitService.RateLimitDecision;
import com.dataapi.governance.resilience.OrthogonalResilienceManager;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Full 10-step Data Plane execution pipeline:
 * 1) Snapshot staleness lease gate -> 2) Route lookup -> 3) M2M Auth (JWT w/ credId or HMAC 600s Nonce)
 * & version-scoped Subscription -> 4) Pre-cache dataset whitelist -> 5) 5-tier QPS Rate Limit &
 * same-slot {subId} Day+Month Quota reserve -> 6) Epoch-keyed L1/L2 Cache -> 7) Orthogonal 2-tier
 * Circuit Breakers -> 8) Watchdog Physical Concurrency Lease + origin execution -> 9) Fallback Policy
 * & Masking -> 10) Idempotent Quota Refund on 5xx / STATIC / STALE fallback.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class RuntimeApiController {

    private final ContiguousWatermarkSyncManager syncManager;
    private final DataPlaneNodeHeartbeat nodeHeartbeat;
    private final M2MAuthService authService;
    private final DistributedRateLimitService rateLimitService;
    private final SameSlotQuotaService quotaService;
    private final L2ResponseCacheService l2CacheService;
    private final OrthogonalResilienceManager resilienceManager;
    private final PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    private final DatasourcePoolManager poolManager;
    private final MySqlQueryExecutor mySqlExecutor;
    private final ElasticsearchQueryExecutor esExecutor;
    private final SqlSecurityAuditor sqlAuditor;
    private final MaskingService maskingService;
    private final ParamSchemaValidator paramSchemaValidator;
    private final AsyncAccessLogWriter accessLogWriter;
    private final RuntimeMetricsRecorder metricsRecorder;
    private final ObjectMapper objectMapper;

    @RequestMapping(value = "/api/{workspaceCode}/{versionTag}/**", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<ApiResponse<?>> invoke(@PathVariable String workspaceCode,
                                                 @PathVariable String versionTag,
                                                 @RequestParam Map<String, String> queryParams,
                                                 @RequestBody(required = false) byte[] rawBody,
                                                 HttpServletRequest request) {
        long startMs = System.currentTimeMillis();
        String requestId = "req_" + UUID.randomUUID().toString().replace("-", "");
        QuotaReservation quotaReservation = null;
        RateLimitDecision rlDecision = null;
        ApiVersion version = null;
        DatasourceEntity ds = null;
        AuthContext auth = null;
        int httpStatus = 200;
        String errorCode = "0";
        String outcome = "PASSED";
        int quotaCharged = 0;
        long queryLatencyMs = 0L;
        int rowCount = 0;
        String errorMsg = null;

        try {
            // 1. Snapshot staleness lease gate (ADR-0008)
            if (!syncManager.isLeaseHealthy()) {
                outcome = "STALE_LEASE_REJECTED";
                throw new BusinessException(ErrorCode.SNAPSHOT_LEASE_EXPIRED,
                        "Data plane metadata snapshot lease expired or still bootstrapping");
            }

            // 2. Route & published/deprecated API Version lookup
            String prefix = "/api/" + workspaceCode + "/" + versionTag;
            String apiPath = request.getRequestURI().substring(prefix.length());
            if (apiPath.isEmpty()) apiPath = "/";
            RuntimeSnapshot snapshot = syncManager.currentSnapshot();
            String routeKey = RuntimeSnapshot.routeKey(workspaceCode, request.getMethod(), apiPath, versionTag);
            version = snapshot.getPublishedRoutes().get(routeKey);
            if (version == null) {
                outcome = "API_NOT_FOUND";
                throw new BusinessException(ErrorCode.API_NOT_FOUND, "No published API at " + routeKey);
            }

            ds = snapshot.getDatasourcesById().get(version.getDatasourceId());
            if (ds == null || !"ENABLED".equals(ds.getStatus())) {
                outcome = "DATASOURCE_UNAVAILABLE";
                throw new BusinessException(ErrorCode.DATASOURCE_UNAVAILABLE, "Target datasource is disabled or missing");
            }
            PhysicalEndpoint routeEndpoint = snapshot.getPhysicalEndpointsById().get(ds.getPhysicalEndpointId());
            if (routeEndpoint == null || !"ENABLED".equals(routeEndpoint.getStatus())) {
                outcome = "DATASOURCE_UNAVAILABLE";
                throw new BusinessException(ErrorCode.DATASOURCE_UNAVAILABLE, "Physical Endpoint is disabled or missing");
            }
            GuardrailConfig guardrails = parseJson(version.getGuardrailConfig(), GuardrailConfig.class, new GuardrailConfig());

            // 3. M2M Authentication & Version-Scoped Subscription Authorization
            auth = authService.authenticateAndAuthorize(
                    snapshot, version.getId(), guardrails, request, queryParams, rawBody);

            // 4. Pre-cache dataset whitelist gate + Parameter parsing & paramSchema validation BEFORE Rate Limit / Quota!
            Set<String> allowedDatasets = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
            Set<String> referencedDatasets = new LinkedHashSet<>(fromJsonList(version.getReferencedDatasets()));
            try {
                sqlAuditor.validateDatasetWhitelist(referencedDatasets, allowedDatasets);
            } catch (BusinessException be) {
                outcome = "DATASET_DENIED";
                throw be;
            }
            Map<String, Object> params = mergeParams(queryParams, rawBody);
            paramSchemaValidator.validateAndApplyDefaults(version.getParamSchema(), params);

            // 5. Quota read-only pre-check -> 5-tier QPS Rate Limit -> Atomic {subId} Day+Month Quota Reserve
            int activeReplicas = nodeHeartbeat.getActiveReplicaCount();
            quotaService.preCheckReadOnly(auth.getSubscription());
            rlDecision = rateLimitService.checkAllTiers(
                    snapshot, ds.getPhysicalEndpointId(), ds.getId(), version.getApiId(),
                    auth.getAppId(), auth.getSubscription(), activeReplicas);
            if (!rlDecision.isAllowed()) {
                httpStatus = ErrorCode.RATE_LIMIT_EXCEEDED.getHttpStatus().value();
                errorCode = ErrorCode.RATE_LIMIT_EXCEEDED.getCode();
                outcome = "RATE_LIMITED";
                errorMsg = "Rate limit exceeded on tier " + rlDecision.getRejectedTier();
                return ResponseEntity.status(ErrorCode.RATE_LIMIT_EXCEEDED.getHttpStatus())
                        .header("X-Request-Id", requestId)
                        .header("X-RateLimit-Limit", String.valueOf(rlDecision.getLimit()))
                        .header("X-RateLimit-Remaining", String.valueOf(rlDecision.getRemaining()))
                        .header("Retry-After", String.valueOf(rlDecision.getRetryAfterSeconds()))
                        .body(ApiResponse.fail(requestId, ErrorCode.RATE_LIMIT_EXCEEDED, errorMsg));
            }
            quotaReservation = quotaService.reserve(auth.getSubscription(), requestId, activeReplicas);
            quotaCharged = quotaReservation.isReserved() ? 1 : 0;

            CacheConfig cacheConfig = parseJson(version.getCacheConfig(), CacheConfig.class, new CacheConfig());
            String cacheKey = buildEpochCacheKey(version, ds, params);

            // 6. Epoch-keyed L1 (Caffeine) & L2 (Redis) Response Cache Lookup
            if (Boolean.TRUE.equals(cacheConfig.getEnabled())) {
                if (Boolean.TRUE.equals(cacheConfig.getL1Enabled())) {
                    ContiguousWatermarkSyncManager.L1CacheEntry cachedL1 =
                            syncManager.getL1ResponseCache().getIfPresent(cacheKey);
                    if (cachedL1 != null) {
                        outcome = "CACHE_HIT_L1";
                        if (Boolean.FALSE.equals(cacheConfig.getCacheHitCountsQuota())) {
                            quotaService.refundIdempotent(quotaReservation);
                            quotaCharged = 0;
                        }
                        return okWithHeaders(requestId, rlDecision, "HIT-L1", null,
                                copyWithRequestId(cachedL1.response(), requestId));
                    }
                }
                Optional<L2ResponseCacheService.CachedEnvelope> l2Opt = l2CacheService.get(cacheKey);
                if (l2Opt.isPresent() && l2Opt.get().isFresh(System.currentTimeMillis())) {
                    ApiResponse<?> l2Resp = objectMapper.readValue(l2Opt.get().getPayloadJson(), ApiResponse.class);
                    outcome = "CACHE_HIT_L2";
                    if (Boolean.TRUE.equals(cacheConfig.getL1Enabled())) {
                        syncManager.getL1ResponseCache().put(cacheKey,
                                new ContiguousWatermarkSyncManager.L1CacheEntry(l2Resp, l1TtlMillis(cacheConfig)));
                    }
                    if (Boolean.FALSE.equals(cacheConfig.getCacheHitCountsQuota())) {
                        quotaService.refundIdempotent(quotaReservation);
                        quotaCharged = 0;
                    }
                    return okWithHeaders(requestId, rlDecision, "HIT-L2", null,
                            copyWithRequestId(l2Resp, requestId));
                }
            }

            // 7 & 8. Execute Origin under Orthogonal 2-Tier Circuit Breakers + Watchdog Physical Concurrency Lease
            CircuitBreakerPolicy dsCbPolicy = snapshot.getCircuitBreakerPolicies()
                    .get(RuntimeSnapshot.policyKey("DATASOURCE", ds.getId()));
            CircuitBreakerPolicy apiCbPolicy = snapshot.getCircuitBreakerPolicies()
                    .get(RuntimeSnapshot.policyKey("DATA_API", version.getApiId()));

            PhysicalEndpoint pe = snapshot.getPhysicalEndpointsById().get(ds.getPhysicalEndpointId());
            int physicalHardCap = pe != null && pe.getMaxClusterConcurrent() != null ? pe.getMaxClusterConcurrent() : 40;
            int maxOriginExecMs = pe != null && pe.getMaxQueryExecutionMs() != null ? pe.getMaxQueryExecutionMs() : 30000;
            BudgetConfig budget = parseJson(ds.getBudgetConfig(), BudgetConfig.class, new BudgetConfig());
            int dsBudgetCap = budget.getClusterMaxConcurrent() != null ? budget.getClusterMaxConcurrent() : physicalHardCap;
            long callerTimeoutMs = guardrails.getQueryTimeoutMs() != null ? guardrails.getQueryTimeoutMs() : 10000L;

            final DatasourceEntity targetDs = ds;
            final ApiVersion targetVersion = version;
            final MySqlExecutionTracker mysqlTracker = new MySqlExecutionTracker(
                    requestId, () -> poolManager.openMySqlControlConnection(targetDs));
            QueryExecutionResult execResult;
            try {
                execResult = resilienceManager.execute(
                        targetDs.getId(), dsCbPolicy, targetVersion.getApiId(), apiCbPolicy,
                        () -> concurrencyLeaseManager.executeBounded(
                                targetDs.getPhysicalEndpointId(), physicalHardCap, targetDs.getId(), dsBudgetCap,
                                callerTimeoutMs, maxOriginExecMs,
                                beforeDispatch -> executeOriginQuery(targetDs, targetVersion, params, allowedDatasets,
                                        guardrails, maxOriginExecMs, requestId, physicalHardCap, mysqlTracker, beforeDispatch),
                                () -> triggerOriginCancel(targetDs, requestId, mysqlTracker),
                                () -> confirmOriginTerminated(targetDs, requestId, mysqlTracker)
                        ));
            } catch (BusinessException | DatasourceConnectivityException originFailure) {
                ResponseEntity<ApiResponse<?>> fallbackResp = tryFallback(
                        requestId, rlDecision, apiCbPolicy, dsCbPolicy, cacheConfig, cacheKey, quotaReservation);
                if (fallbackResp != null) {
                    String fbHeader = fallbackResp.getHeaders().getFirst("X-DataApi-Fallback");
                    outcome = "static".equals(fbHeader) ? "FALLBACK_STATIC" : "FALLBACK_STALE";
                    if ("FALLBACK_STATIC".equals(outcome) || !Boolean.TRUE.equals(cacheConfig.getStaleCacheCountsQuota())) {
                        quotaCharged = 0;
                    }
                    return fallbackResp;
                }
                quotaService.refundIdempotent(quotaReservation);
                quotaCharged = 0;
                if (originFailure instanceof DatasourceConnectivityException dce) {
                    throw new BusinessException(ErrorCode.DATASOURCE_UNAVAILABLE, dce.getMessage(), dce);
                }
                throw originFailure;
            }

            queryLatencyMs = execResult.getQueryLatencyMs();
            List<MaskingRule> maskingRules = parseMaskingRules(version.getMaskingRules());
            MaskingResult masked = maskingService.apply(execResult.getRows(), maskingRules);
            // A REGEX rule legitimately matches nothing for some rows; only flag rules whose field is
            // absent from the result columns entirely, which usually means the template/schema drifted.
            if (!MaskingRuleValidator.findMissingFields(execResult.getColumns(), maskingRules).isEmpty()) {
                metricsRecorder.recordMaskingMiss(version.getId());
            }
            rowCount = masked.getRows().size();
            ApiResponse<List<Map<String, Object>>> response = ApiResponse.ok(requestId, masked.getRows(), execResult.getPageMeta());

            if (Boolean.TRUE.equals(cacheConfig.getEnabled())) {
                if (Boolean.TRUE.equals(cacheConfig.getL1Enabled())) {
                    syncManager.getL1ResponseCache().put(cacheKey,
                            new ContiguousWatermarkSyncManager.L1CacheEntry(response, l1TtlMillis(cacheConfig)));
                }
                l2CacheService.put(cacheKey, objectMapper.writeValueAsString(response),
                        cacheConfig.getL2TtlSeconds() != null ? cacheConfig.getL2TtlSeconds() : 60,
                        cacheConfig.getStaleTtlSeconds() != null ? cacheConfig.getStaleTtlSeconds() : 300);
            }

            return okWithHeaders(requestId, rlDecision, "MISS", null, response);
        } catch (BusinessException ex) {
            httpStatus = ex.getErrorCode().getHttpStatus().value();
            errorCode = ex.getErrorCode().getCode();
            errorMsg = ex.getMessage();
            if ("PASSED".equals(outcome)) {
                outcome = ex.getErrorCode().getCode();
            }
            if (ex.getErrorCode().getHttpStatus().is5xxServerError()) {
                quotaService.refundIdempotent(quotaReservation);
                quotaCharged = 0;
            }
            return ResponseEntity.status(ex.getErrorCode().getHttpStatus())
                    .header("X-Request-Id", requestId)
                    .body(ApiResponse.fail(requestId, ex.getErrorCode(), ex.getMessage()));
        } catch (Exception ex) {
            httpStatus = ErrorCode.INTERNAL_ERROR.getHttpStatus().value();
            errorCode = ErrorCode.INTERNAL_ERROR.getCode();
            outcome = "INTERNAL_ERROR";
            errorMsg = ex.getMessage();
            quotaService.refundIdempotent(quotaReservation);
            quotaCharged = 0;
            log.error("Data plane execution failed requestId={}", requestId, ex);
            return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.getHttpStatus())
                    .header("X-Request-Id", requestId)
                    .body(ApiResponse.fail(requestId, ErrorCode.INTERNAL_ERROR,
                            ErrorCode.INTERNAL_ERROR.getDefaultMessage()));
        } finally {
            long totalLatency = System.currentTimeMillis() - startMs;
            metricsRecorder.record(workspaceCode, outcome, httpStatus, totalLatency);
            accessLogWriter.offer(AccessLog.builder()
                    .requestId(requestId)
                    .workspaceCode(workspaceCode)
                    .apiId(version != null ? version.getApiId() : null)
                    .apiVersionId(version != null ? version.getId() : null)
                    .apiVersionTag(versionTag)
                    .datasourceId(ds != null ? ds.getId() : null)
                    .physicalEndpointId(ds != null ? ds.getPhysicalEndpointId() : null)
                    .appId(auth != null ? auth.getAppId() : null)
                    .credId(auth != null ? auth.getCredId() : null)
                    .appKey(auth != null ? auth.getAppKey() : null)
                    .clientIp(request.getRemoteAddr())
                    .httpMethod(request.getMethod())
                    .requestPath(request.getRequestURI())
                    .httpStatus(httpStatus)
                    .errorCode(errorCode)
                    .governanceOutcome(outcome)
                    .quotaCharged(quotaCharged)
                    .totalLatencyMs((int) totalLatency)
                    .queryLatencyMs((int) queryLatencyMs)
                    .rowCount(rowCount)
                    .errorMessage(errorMsg)
                    .build());
        }
    }

    private QueryExecutionResult executeOriginQuery(DatasourceEntity ds,
                                                    ApiVersion version,
                                                    Map<String, Object> params,
                                                    Set<String> allowedDatasets,
                                                    GuardrailConfig guardrails,
                                                    int maxOriginExecMs,
                                                    String requestId,
                                                    int physicalHardCap,
                                                    MySqlExecutionTracker mysqlTracker,
                                                    Runnable beforeDispatch) {
        if ("MYSQL".equalsIgnoreCase(ds.getType())) {
            var pool = poolManager.getOrCreateMySqlPool(ds, Math.max(2, physicalHardCap));
            if ("WIZARD".equalsIgnoreCase(version.getQueryMode())) {
                WizardConfig wizard = parseJson(version.getWizardConfig(), WizardConfig.class, new WizardConfig());
                return mySqlExecutor.executeWizard(pool, wizard, params, allowedDatasets,
                        guardrails, maxOriginExecMs, mysqlTracker, beforeDispatch);
            }
            return mySqlExecutor.executeTemplate(pool, version.getQueryTemplate(), params, allowedDatasets,
                    guardrails, maxOriginExecMs, mysqlTracker, beforeDispatch);
        } else {
            var esClient = poolManager.getOrCreateEsClient(ds);
            if ("WIZARD".equalsIgnoreCase(version.getQueryMode())) {
                WizardConfig wizard = parseJson(version.getWizardConfig(), WizardConfig.class, new WizardConfig());
                return esExecutor.executeWizard(esClient, wizard, params, allowedDatasets, guardrails, requestId, beforeDispatch);
            }
            return esExecutor.executeTemplate(esClient, version.getDatasetName(), version.getQueryTemplate(),
                    params, allowedDatasets, guardrails, requestId, beforeDispatch);
        }
    }

    private void triggerOriginCancel(DatasourceEntity ds, String requestId, MySqlExecutionTracker mysqlTracker) {
        if ("MYSQL".equalsIgnoreCase(ds.getType())) {
            mysqlTracker.cancelOnOrigin();
        } else if ("ELASTICSEARCH".equalsIgnoreCase(ds.getType())) {
            var esClient = poolManager.getOrCreateEsClient(ds);
            esExecutor.cancelAndConfirmByOpaqueId(esClient, requestId);
        }
    }

    private boolean confirmOriginTerminated(DatasourceEntity ds, String requestId, MySqlExecutionTracker mysqlTracker) {
        if ("MYSQL".equalsIgnoreCase(ds.getType())) {
            return mysqlTracker.confirmOriginTerminated();
        }
        if ("ELASTICSEARCH".equalsIgnoreCase(ds.getType())) {
            var esClient = poolManager.getOrCreateEsClient(ds);
            return esExecutor.cancelAndConfirmByOpaqueId(esClient, requestId);
        }
        return true;
    }

    private ResponseEntity<ApiResponse<?>> tryFallback(String requestId,
                                                       RateLimitDecision rlDecision,
                                                       CircuitBreakerPolicy apiPolicy,
                                                       CircuitBreakerPolicy dsPolicy,
                                                       CacheConfig cacheConfig,
                                                       String cacheKey,
                                                       QuotaReservation quotaReservation) {
        boolean apiEnabled = apiPolicy != null && Integer.valueOf(1).equals(apiPolicy.getEnabled());
        boolean dsEnabled = dsPolicy != null && Integer.valueOf(1).equals(dsPolicy.getEnabled());
        CircuitBreakerPolicy active = (apiEnabled && !"FAIL_FAST".equalsIgnoreCase(apiPolicy.getFallbackType()))
                ? apiPolicy
                : (dsEnabled ? dsPolicy : null);
        if (active == null || active.getFallbackType() == null || "FAIL_FAST".equalsIgnoreCase(active.getFallbackType())) {
            return null;
        }
        if ("STATIC_JSON".equalsIgnoreCase(active.getFallbackType())) {
            quotaService.refundIdempotent(quotaReservation);
            Object staticData = parseRawJson(active.getFallbackPayload());
            return okWithHeaders(requestId, rlDecision, "BYPASS", "static", ApiResponse.ok(requestId, staticData));
        }
        if ("STALE_CACHE".equalsIgnoreCase(active.getFallbackType())) {
            Optional<L2ResponseCacheService.CachedEnvelope> stale = l2CacheService.get(cacheKey);
            if (stale.isPresent()) {
                try {
                    ApiResponse<?> resp = objectMapper.readValue(stale.get().getPayloadJson(), ApiResponse.class);
                    if (!Boolean.TRUE.equals(cacheConfig.getStaleCacheCountsQuota())) {
                        quotaService.refundIdempotent(quotaReservation);
                    }
                    return okWithHeaders(requestId, rlDecision, "STALE", "stale-cache",
                            copyWithRequestId(resp, requestId));
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private long l1TtlMillis(CacheConfig cacheConfig) {
        return TimeUnit.SECONDS.toMillis(cacheConfig.getL1TtlSeconds() != null
                ? Math.max(1, cacheConfig.getL1TtlSeconds()) : 15);
    }

    private ApiResponse<?> copyWithRequestId(ApiResponse<?> cached, String requestId) {
        return ApiResponse.builder()
                .code(cached.getCode())
                .message(cached.getMessage())
                .requestId(requestId)
                .data(cached.getData())
                .page(cached.getPage())
                .build();
    }

    private ResponseEntity<ApiResponse<?>> okWithHeaders(String requestId,
                                                         RateLimitDecision rl,
                                                         String cacheStatus,
                                                         String fallbackMode,
                                                         ApiResponse<?> body) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header("X-Request-Id", requestId)
                .header("X-DataApi-Cache", cacheStatus);
        if (rl != null && rl.getLimit() > 0) {
            builder.header("X-RateLimit-Limit", String.valueOf(rl.getLimit()));
            builder.header("X-RateLimit-Remaining", String.valueOf(rl.getRemaining()));
        }
        if (fallbackMode != null) {
            builder.header("X-DataApi-Fallback", fallbackMode);
        }
        return builder.body(body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mergeParams(Map<String, String> queryParams, byte[] rawBody) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (queryParams != null) params.putAll(queryParams);
        if (rawBody != null && rawBody.length > 0) {
            try {
                Map<String, Object> bodyMap = objectMapper.readValue(rawBody, Map.class);
                if (bodyMap != null) params.putAll(bodyMap);
            } catch (Exception e) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Request body must be valid JSON object");
            }
        }
        return params;
    }

    private String buildEpochCacheKey(ApiVersion version, DatasourceEntity ds, Map<String, Object> params) {
        try {
            TreeMap<String, Object> sorted = new TreeMap<>(params);
            String paramHash = HmacAuthUtil.sha256Hex(objectMapper.writeValueAsString(sorted).getBytes(StandardCharsets.UTF_8));
            return "cache:resp:" + version.getId()
                    + ":" + (ds.getPolicyEpoch() != null ? ds.getPolicyEpoch() : 1L)
                    + ":" + (version.getCacheEpoch() != null ? version.getCacheEpoch() : 1L)
                    + ":" + paramHash;
        } catch (Exception e) {
            return "cache:resp:" + version.getId() + ":" + UUID.randomUUID();
        }
    }

    private Object parseRawJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return json;
        }
    }

    private <T> T parseJson(String json, Class<T> clazz, T fallback) {
        if (json == null || json.isBlank()) return fallback;
        try {
            return objectMapper.readValue(json, clazz);
        } catch (Exception e) {
            return fallback;
        }
    }

    private List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<MaskingRule> parseMaskingRules(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Invalid masking_rules definition", e);
        }
    }
}
