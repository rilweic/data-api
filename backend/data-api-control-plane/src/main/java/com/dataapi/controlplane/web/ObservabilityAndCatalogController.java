package com.dataapi.controlplane.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.service.OpenApiExportService;
import com.dataapi.controlplane.service.OpenApiExportService.ApiDocBundle;
import com.dataapi.controlplane.service.SchemaDriftService;
import com.dataapi.controlplane.service.SchemaDriftService.DriftReport;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequiredArgsConstructor
public class ObservabilityAndCatalogController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MIN_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final DateTimeFormatter LABEL_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final AccessLogMapper accessLogMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final WorkspaceMapper workspaceMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final SchemaDriftService schemaDriftService;
    private final OpenApiExportService openApiExportService;
    private final AuthorizationService authz;
    private final StringRedisTemplate redisTemplate;

    @PostMapping("/console-api/v1/datasources/{id}/sync-metadata")
    public ApiResponse<DriftReport> syncDatasourceMetadata(@PathVariable Long id) {
        authz.requireDatasourceRole(id, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), schemaDriftService.syncAndDetectDrift(id));
    }

    @GetMapping("/console-api/v1/observability/overview")
    public ApiResponse<Map<String, Object>> overview(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        Set<Long> allowedWorkspaces = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        LocalDateTime now = LocalDateTime.now(ZONE);
        List<Map<String, Object>> series = new ArrayList<>();
        long totalRequests30m = 0;
        long totalRateLimited30m = 0;
        long totalCircuitOrTimeout30m = 0;

        for (int i = 29; i >= 0; i--) {
            LocalDateTime slot = now.minusMinutes(i);
            String key = "metrics:min:" + slot.format(MIN_FMT);
            Map<Object, Object> hash = Map.of();
            try {
                hash = redisTemplate.opsForHash().entries(key);
            } catch (Exception ignored) {
            }
            long total = parseLong(hash.get("total"));
            long success = parseLong(hash.get("success"));
            long rateLimited = parseLong(hash.get("rate_limited"));
            long circuitOrTimeout = parseLong(hash.get("circuit_or_timeout"));
            long latencySum = parseLong(hash.get("latency_sum_ms"));
            long avgLatency = total > 0 ? latencySum / total : 0;

            totalRequests30m += total;
            totalRateLimited30m += rateLimited;
            totalCircuitOrTimeout30m += circuitOrTimeout;

            series.add(Map.of(
                    "time", slot.format(LABEL_FMT),
                    "total", total,
                    "success", success,
                    "rateLimited", rateLimited,
                    "circuitOrTimeout", circuitOrTimeout,
                    "avgLatencyMs", avgLatency
            ));
        }

        long publishedVersionCount;
        long pendingSubscriptions;
        long driftedApis;
        if (allowedWorkspaces == null) {
            publishedVersionCount = apiVersionMapper.selectCount(
                    new LambdaQueryWrapper<ApiVersion>().eq(ApiVersion::getStatus, "PUBLISHED"));
            pendingSubscriptions = subscriptionMapper.selectCount(
                    new LambdaQueryWrapper<Subscription>().eq(Subscription::getStatus, "PENDING"));
            driftedApis = dataApiMapper.selectCount(
                    new LambdaQueryWrapper<DataApi>().eq(DataApi::getDriftStatus, "DRIFT_DETECTED"));
        } else if (allowedWorkspaces.isEmpty()) {
            publishedVersionCount = 0;
            pendingSubscriptions = 0;
            driftedApis = 0;
        } else {
            List<Long> apiIds = dataApiMapper.selectList(
                            new LambdaQueryWrapper<DataApi>().in(DataApi::getWorkspaceId, allowedWorkspaces))
                    .stream().map(DataApi::getId).toList();
            publishedVersionCount = apiIds.isEmpty() ? 0 : apiVersionMapper.selectCount(
                    new LambdaQueryWrapper<ApiVersion>().in(ApiVersion::getApiId, apiIds).eq(ApiVersion::getStatus, "PUBLISHED"));
            pendingSubscriptions = apiIds.isEmpty() ? 0 : subscriptionMapper.selectCount(
                    new LambdaQueryWrapper<Subscription>().in(Subscription::getApiId, apiIds).eq(Subscription::getStatus, "PENDING"));
            driftedApis = dataApiMapper.selectCount(
                    new LambdaQueryWrapper<DataApi>().in(DataApi::getWorkspaceId, allowedWorkspaces).eq(DataApi::getDriftStatus, "DRIFT_DETECTED"));
        }

        return ApiResponse.ok(UUID.randomUUID().toString(), Map.of(
                "totalRequests30m", totalRequests30m,
                "totalRateLimited30m", totalRateLimited30m,
                "totalCircuitOrTimeout30m", totalCircuitOrTimeout30m,
                "publishedVersionCount", publishedVersionCount,
                "pendingSubscriptions", pendingSubscriptions,
                "driftedApis", driftedApis,
                "series", series
        ));
    }

    @GetMapping("/console-api/v1/observability/access-logs")
    public ApiResponse<List<AccessLog>> queryAccessLogs(@RequestParam(required = false) Long workspaceId,
                                                        @RequestParam(required = false) String requestId,
                                                        @RequestParam(required = false) String appKey,
                                                        @RequestParam(required = false) String governanceOutcome,
                                                        @RequestParam(required = false) Integer httpStatus,
                                                        @RequestParam(defaultValue = "50") int limit) {
        SysUser user = authz.requireConsoleUser();
        Set<String> allowedCodes = authz.resolveAuthorizedWorkspaceCodes(user, workspaceId);
        if (allowedCodes != null && allowedCodes.isEmpty()) {
            return ApiResponse.ok(UUID.randomUUID().toString(), List.of());
        }
        int safeLimit = Math.min(Math.max(1, limit), 200);
        LambdaQueryWrapper<AccessLog> qw = new LambdaQueryWrapper<AccessLog>()
                .orderByDesc(AccessLog::getRequestedAt)
                .last("LIMIT " + safeLimit);
        if (allowedCodes != null) {
            qw.in(AccessLog::getWorkspaceCode, allowedCodes);
        }
        if (requestId != null && !requestId.isBlank()) qw.eq(AccessLog::getRequestId, requestId.trim());
        if (appKey != null && !appKey.isBlank()) qw.eq(AccessLog::getAppKey, appKey.trim());
        if (governanceOutcome != null && !governanceOutcome.isBlank()) qw.eq(AccessLog::getGovernanceOutcome, governanceOutcome.trim());
        if (httpStatus != null) qw.eq(AccessLog::getHttpStatus, httpStatus);
        return ApiResponse.ok(UUID.randomUUID().toString(), accessLogMapper.selectList(qw));
    }

    // --- Developer Portal API Marketplace & OpenAPI 3.0 ---

    @GetMapping("/portal-api/v1/catalog")
    public ApiResponse<List<Map<String, Object>>> portalCatalog(@RequestParam(required = false) String keyword) {
        authz.requirePortalUser();
        Map<Long, Workspace> wsMap = workspaceMapper.selectList(null).stream()
                .collect(Collectors.toMap(Workspace::getId, w -> w, (a, b) -> b));
        Map<Long, DataApi> apiMap = dataApiMapper.selectList(null).stream()
                .collect(Collectors.toMap(DataApi::getId, a -> a, (a, b) -> b));
        List<ApiVersion> published = apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .in(ApiVersion::getStatus, List.of("PUBLISHED", "DEPRECATED"))
                .orderByDesc(ApiVersion::getPublishedAt));

        List<Map<String, Object>> result = new ArrayList<>();
        for (ApiVersion ver : published) {
            DataApi api = apiMap.get(ver.getApiId());
            if (api == null) continue;
            Workspace ws = wsMap.get(api.getWorkspaceId());
            if (ws == null) continue;
            if (keyword != null && !keyword.isBlank()) {
                String kw = keyword.toLowerCase(Locale.ROOT);
                if (!api.getName().toLowerCase(Locale.ROOT).contains(kw)
                        && !api.getApiPath().toLowerCase(Locale.ROOT).contains(kw)) {
                    continue;
                }
            }
            String fullPath = "/api/" + ws.getCode() + "/" + ver.getVersionTag() + api.getApiPath();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("apiVersionId", ver.getId());
            item.put("apiId", api.getId());
            item.put("workspaceCode", ws.getCode());
            item.put("name", api.getName());
            item.put("description", api.getDescription());
            item.put("httpMethod", api.getHttpMethod());
            item.put("fullPath", fullPath);
            item.put("versionTag", ver.getVersionTag());
            item.put("status", ver.getStatus());
            item.put("accessLevel", api.getAccessLevel());
            item.put("publishedAt", ver.getPublishedAt());
            result.add(item);
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), result);
    }

    @GetMapping("/portal-api/v1/catalog/versions/{versionId}/openapi")
    public ApiResponse<ApiDocBundle> exportOpenApi(@PathVariable Long versionId,
                                                   @RequestParam(required = false) String gatewayBaseUrl) {
        authz.requirePortalUser();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                openApiExportService.generateForVersion(versionId, gatewayBaseUrl));
    }

    @GetMapping("/portal-api/v1/subscriptions")
    public ApiResponse<List<Subscription>> mySubscriptions(@RequestParam(required = false) Long appId) {
        SysUser user = authz.requirePortalUser();
        if (appId != null) {
            authz.requirePortalAppOwner(appId);
            return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionMapper.selectList(
                    new LambdaQueryWrapper<Subscription>().eq(Subscription::getAppId, appId).orderByDesc(Subscription::getId)));
        }
        if (authz.isSuperAdmin(user)) {
            return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionMapper.selectList(
                    new LambdaQueryWrapper<Subscription>().orderByDesc(Subscription::getId)));
        }
        List<Long> ownedAppIds = consumerAppMapper.selectList(
                        new LambdaQueryWrapper<ConsumerApp>().eq(ConsumerApp::getOwnerUserId, user.getId()))
                .stream().map(ConsumerApp::getId).toList();
        if (ownedAppIds.isEmpty()) {
            return ApiResponse.ok(UUID.randomUUID().toString(), List.of());
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionMapper.selectList(
                new LambdaQueryWrapper<Subscription>().in(Subscription::getAppId, ownedAppIds).orderByDesc(Subscription::getId)));
    }

    private long parseLong(Object v) {
        if (v == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return 0L;
        }
    }
}
