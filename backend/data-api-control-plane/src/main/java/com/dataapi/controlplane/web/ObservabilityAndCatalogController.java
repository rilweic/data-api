package com.dataapi.controlplane.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.common.model.PageMeta;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.service.OpenApiExportService;
import com.dataapi.controlplane.service.OpenApiExportService.ApiDocBundle;
import com.dataapi.controlplane.service.SchemaDriftService;
import com.dataapi.controlplane.service.SchemaDriftService.DriftReport;
import com.dataapi.governance.quota.SameSlotQuotaService;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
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
    private final DatasetMetadataMapper datasetMetadataMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiCategoryMapper apiCategoryMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final WorkspaceMapper workspaceMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final SchemaDriftService schemaDriftService;
    private final OpenApiExportService openApiExportService;
    private final AuthorizationService authz;
    private final StringRedisTemplate redisTemplate;

    @GetMapping("/console-api/v1/datasources/{id}/datasets")
    public ApiResponse<List<DatasetMetadata>> listDatasets(@PathVariable Long id) {
        authz.requireDatasourceRole(id, AuthorizationService.ANY_MEMBER);
        return ApiResponse.ok(UUID.randomUUID().toString(), datasetMetadataMapper.selectList(
                new LambdaQueryWrapper<DatasetMetadata>().eq(DatasetMetadata::getDatasourceId, id)
                        .orderByAsc(DatasetMetadata::getDatasetName)));
    }

    @PostMapping("/console-api/v1/datasources/{id}/sync-metadata")
    public ApiResponse<DriftReport> syncDatasourceMetadata(@PathVariable Long id) {
        authz.requireDatasourceRole(id, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), schemaDriftService.syncAndDetectDrift(id));
    }

    @GetMapping("/console-api/v1/observability/overview")
    public ApiResponse<Map<String, Object>> overview(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        Set<Long> allowedWorkspaces = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        Set<String> allowedWorkspaceCodes = authz.resolveAuthorizedWorkspaceCodes(user, workspaceId);
        LocalDateTime now = LocalDateTime.now(ZONE);
        List<Map<String, Object>> series = new ArrayList<>();
        long totalRequests30m = 0;
        long totalRateLimited30m = 0;
        long totalCircuitOrTimeout30m = 0;

        for (int i = 29; i >= 0; i--) {
            LocalDateTime slot = now.minusMinutes(i);
            Map<Object, Object> hash = readMinuteMetrics(slot, allowedWorkspaceCodes);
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
                                                        @RequestParam(required = false) Long apiId,
                                                        @RequestParam(required = false) String requestId,
                                                        @RequestParam(required = false) String appKey,
                                                        @RequestParam(required = false) String governanceOutcome,
                                                        @RequestParam(required = false) String errorCode,
                                                        @RequestParam(required = false) Integer httpStatus,
                                                        @RequestParam(required = false)
                                                        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                                                        LocalDateTime startTime,
                                                        @RequestParam(required = false)
                                                        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                                                        LocalDateTime endTime,
                                                        @RequestParam(defaultValue = "0") int offset,
                                                        @RequestParam(defaultValue = "50") int limit) {
        SysUser user = authz.requireConsoleUser();
        Set<String> allowedCodes = authz.resolveAuthorizedWorkspaceCodes(user, workspaceId);
        int safeLimit = Math.min(Math.max(1, limit), 200);
        int safeOffset = Math.max(0, offset);
        if (allowedCodes != null && allowedCodes.isEmpty()) {
            return ApiResponse.ok(UUID.randomUUID().toString(), List.of(), PageMeta.builder()
                    .mode("OFFSET").page(1).pageSize(safeLimit).total(0L).hasMore(false).build());
        }
        LambdaQueryWrapper<AccessLog> qw = new LambdaQueryWrapper<>();
        if (allowedCodes != null) qw.in(AccessLog::getWorkspaceCode, allowedCodes);
        if (apiId != null) qw.eq(AccessLog::getApiId, apiId);
        if (requestId != null && !requestId.isBlank()) qw.eq(AccessLog::getRequestId, requestId.trim());
        if (appKey != null && !appKey.isBlank()) qw.eq(AccessLog::getAppKey, appKey.trim());
        if (governanceOutcome != null && !governanceOutcome.isBlank()) {
            qw.eq(AccessLog::getGovernanceOutcome, governanceOutcome.trim());
        }
        if (errorCode != null && !errorCode.isBlank()) qw.eq(AccessLog::getErrorCode, errorCode.trim());
        if (httpStatus != null) qw.eq(AccessLog::getHttpStatus, httpStatus);
        if (startTime != null) qw.ge(AccessLog::getRequestedAt, startTime);
        if (endTime != null) qw.le(AccessLog::getRequestedAt, endTime);
        long total = accessLogMapper.selectCount(qw);
        List<AccessLog> logs = accessLogMapper.selectList(qw.orderByDesc(AccessLog::getRequestedAt)
                .last("LIMIT " + safeOffset + ", " + safeLimit));
        int page = safeOffset / safeLimit + 1;
        return ApiResponse.ok(UUID.randomUUID().toString(), logs, PageMeta.builder()
                .mode("OFFSET").page(page).pageSize(safeLimit).total(total)
                .hasMore((long) safeOffset + logs.size() < total).build());
    }

    // --- Developer Portal API Marketplace & OpenAPI 3.0 ---

    @GetMapping("/portal-api/v1/catalog/categories")
    public ApiResponse<List<Map<String, Object>>> portalCatalogCategories() {
        authz.requirePortalUser();
        List<ApiCategory> configured = apiCategoryMapper.selectList(new LambdaQueryWrapper<ApiCategory>()
                .orderByAsc(ApiCategory::getSortOrder)
                .orderByAsc(ApiCategory::getId));
        Map<Long, DataApi> apiMap = dataApiMapper.selectList(null).stream()
                .collect(Collectors.toMap(DataApi::getId, a -> a, (a, b) -> b));
        List<ApiVersion> published = apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .in(ApiVersion::getStatus, List.of("PUBLISHED", "DEPRECATED")));

        Map<String, Long> countByCategory = new LinkedHashMap<>();
        for (ApiVersion ver : published) {
            DataApi api = apiMap.get(ver.getApiId());
            if (api == null) continue;
            countByCategory.merge(canonicalCategory(api.getCategory(), configured), 1L, Long::sum);
        }

        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> result = new ArrayList<>();
        for (ApiCategory c : configured) {
            seen.add(c.getName());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", c.getName());
            item.put("description", c.getDescription());
            item.put("count", countByCategory.getOrDefault(c.getName(), 0L));
            result.add(item);
        }
        for (Map.Entry<String, Long> entry : countByCategory.entrySet()) {
            if (seen.add(entry.getKey())) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", entry.getKey());
                item.put("description", "");
                item.put("count", entry.getValue());
                result.add(item);
            }
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), result);
    }

    @GetMapping("/portal-api/v1/catalog")
    public ApiResponse<List<Map<String, Object>>> portalCatalog(@RequestParam(required = false) String keyword,
                                                                @RequestParam(required = false) String category) {
        authz.requirePortalUser();
        List<ApiCategory> configured = apiCategoryMapper.selectList(new LambdaQueryWrapper<ApiCategory>()
                .orderByAsc(ApiCategory::getSortOrder)
                .orderByAsc(ApiCategory::getId));
        Map<Long, Workspace> wsMap = workspaceMapper.selectList(null).stream()
                .collect(Collectors.toMap(Workspace::getId, w -> w, (a, b) -> b));
        Map<Long, DataApi> apiMap = dataApiMapper.selectList(null).stream()
                .collect(Collectors.toMap(DataApi::getId, a -> a, (a, b) -> b));
        List<ApiVersion> published = apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .in(ApiVersion::getStatus, List.of("PUBLISHED", "DEPRECATED"))
                .orderByDesc(ApiVersion::getPublishedAt));
        Map<Long, Long> subscriberCountByVersion = subscriptionMapper.selectList(new LambdaQueryWrapper<Subscription>()
                        .eq(Subscription::getStatus, "APPROVED"))
                .stream()
                .collect(Collectors.groupingBy(Subscription::getApiVersionId, Collectors.counting()));

        List<Map<String, Object>> result = new ArrayList<>();
        for (ApiVersion ver : published) {
            DataApi api = apiMap.get(ver.getApiId());
            if (api == null) continue;
            Workspace ws = wsMap.get(api.getWorkspaceId());
            if (ws == null) continue;
            String apiCategory = canonicalCategory(api.getCategory(), configured);
            if (category != null && !category.isBlank()
                    && !apiCategory.equals(canonicalCategory(category, configured))) {
                continue;
            }
            if (keyword != null && !keyword.isBlank()) {
                String kw = keyword.toLowerCase(Locale.ROOT);
                boolean matches = api.getName().toLowerCase(Locale.ROOT).contains(kw)
                        || api.getApiPath().toLowerCase(Locale.ROOT).contains(kw)
                        || apiCategory.toLowerCase(Locale.ROOT).contains(kw)
                        || (api.getDescription() != null && api.getDescription().toLowerCase(Locale.ROOT).contains(kw));
                if (!matches) {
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
            item.put("category", apiCategory);
            item.put("httpMethod", api.getHttpMethod());
            item.put("fullPath", fullPath);
            item.put("versionTag", ver.getVersionTag());
            item.put("status", ver.getStatus());
            item.put("accessLevel", api.getAccessLevel());
            item.put("subscriberCount", subscriberCountByVersion.getOrDefault(ver.getId(), 0L));
            item.put("hasMasking", ver.getMaskingRules() != null && !ver.getMaskingRules().isBlank() && !"[]".equals(ver.getMaskingRules().trim()));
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

    @GetMapping("/portal-api/v1/subscriptions/{subscriptionId}/usage")
    public ApiResponse<Map<String, Object>> subscriptionUsage(@PathVariable Long subscriptionId) {
        Subscription subscription = subscriptionMapper.selectById(subscriptionId);
        if (subscription == null) {
            throw new com.dataapi.common.error.BusinessException(
                    com.dataapi.common.error.ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found");
        }
        authz.requirePortalAppOwner(subscription.getAppId());
        LocalDate today = LocalDate.now(ZONE);
        Long dayUsed = readQuota(SameSlotQuotaService.dayKey(subscriptionId, today));
        Long monthUsed = readQuota(SameSlotQuotaService.monthKey(subscriptionId, today));
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("subscriptionId", subscriptionId);
        usage.put("dayUsed", dayUsed);
        usage.put("monthUsed", monthUsed);
        usage.put("dayRemaining", remaining(subscription.getApprovedDailyQuota(), dayUsed));
        usage.put("monthRemaining", remaining(subscription.getApprovedMonthlyQuota(), monthUsed));
        usage.put("dayResetDate", today.plusDays(1).toString());
        usage.put("monthResetDate", today.plusMonths(1).withDayOfMonth(1).toString());
        return ApiResponse.ok(UUID.randomUUID().toString(), usage);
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

    private String canonicalCategory(String raw, List<ApiCategory> configured) {
        String normalized = raw == null || raw.isBlank() ? "未分类" : raw.trim();
        for (ApiCategory category : configured) {
            if (category.getName().equalsIgnoreCase(normalized)) return category.getName();
        }
        return normalized;
    }

    private Long readQuota(String key) {
        try {
            String value = redisTemplate.opsForValue().get(key);
            return value == null ? 0L : Long.parseLong(value);
        } catch (Exception e) {
            return null;
        }
    }

    private Long remaining(Long limit, Long used) {
        if (limit == null || used == null) return null;
        return Math.max(0L, limit - used);
    }

    private Map<Object, Object> readMinuteMetrics(LocalDateTime slot, Set<String> allowedWorkspaceCodes) {
        if (allowedWorkspaceCodes != null && allowedWorkspaceCodes.isEmpty()) return Map.of();
        List<String> scopes = allowedWorkspaceCodes == null
                ? Collections.singletonList(null) : new ArrayList<>(allowedWorkspaceCodes);
        Map<String, Long> totals = new HashMap<>();
        for (String scope : scopes) {
            String prefix = scope == null ? "metrics:min:" : "metrics:min:" + scope + ":";
            try {
                Map<Object, Object> values = redisTemplate.opsForHash().entries(prefix + slot.format(MIN_FMT));
                values.forEach((field, value) -> totals.merge(String.valueOf(field), parseLong(value), Long::sum));
            } catch (Exception ignored) {
            }
        }
        return new HashMap<>(totals);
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
