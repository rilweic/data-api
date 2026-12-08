package com.dataapi.domain.sync;

import com.dataapi.domain.entity.*;
import lombok.Builder;
import lombok.Getter;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Immutable point-in-time snapshot of all runtime metadata held in Data Plane memory.
 * Swapped atomically via volatile/AtomicReference after ordered contiguous change application.
 */
@Getter
@Builder(toBuilder = true)
public class RuntimeSnapshot {

    private final long version;
    private final Map<Long, Workspace> workspacesById;
    private final Map<String, Workspace> workspacesByCode;
    private final Map<Long, PhysicalEndpoint> physicalEndpointsById;
    private final Map<Long, DatasourceEntity> datasourcesById;
    private final Map<Long, DataApi> apisById;
    private final Map<Long, ApiVersion> apiVersionsById;
    /** Route key: "{workspaceCode}:{httpMethod}:{normalizedPath}:{versionTag}" -> ApiVersion */
    private final Map<String, ApiVersion> publishedRoutes;
    private final Map<Long, ConsumerApp> consumerAppsById;
    private final Map<Long, AppCredential> credentialsById;
    private final Map<String, AppCredential> credentialsByAppKey;
    /** Subscription key: "{appId}:{apiVersionId}" -> Subscription */
    private final Map<String, Subscription> subscriptionsByAppAndVersion;
    /** RateLimit key: "{targetType}:{targetId}" -> RateLimitPolicy */
    private final Map<String, RateLimitPolicy> rateLimitPolicies;
    /** CircuitBreaker key: "{targetType}:{targetId}" -> CircuitBreakerPolicy */
    private final Map<String, CircuitBreakerPolicy> circuitBreakerPolicies;

    public static String routeKey(String workspaceCode, String httpMethod, String apiPath, String versionTag) {
        String normalizedPath = apiPath.startsWith("/") ? apiPath : "/" + apiPath;
        return workspaceCode + ":" + httpMethod.toUpperCase() + ":" + normalizedPath + ":" + versionTag;
    }

    public static String subscriptionKey(Long appId, Long apiVersionId) {
        return appId + ":" + apiVersionId;
    }

    public static String policyKey(String targetType, Long targetId) {
        return targetType + ":" + targetId;
    }

    public static RuntimeSnapshot empty() {
        return RuntimeSnapshot.builder()
                .version(0L)
                .workspacesById(Collections.emptyMap())
                .workspacesByCode(Collections.emptyMap())
                .physicalEndpointsById(Collections.emptyMap())
                .datasourcesById(Collections.emptyMap())
                .apisById(Collections.emptyMap())
                .apiVersionsById(Collections.emptyMap())
                .publishedRoutes(Collections.emptyMap())
                .consumerAppsById(Collections.emptyMap())
                .credentialsById(Collections.emptyMap())
                .credentialsByAppKey(Collections.emptyMap())
                .subscriptionsByAppAndVersion(Collections.emptyMap())
                .rateLimitPolicies(Collections.emptyMap())
                .circuitBreakerPolicies(Collections.emptyMap())
                .build();
    }

    public static Map<String, ApiVersion> buildPublishedRoutes(Map<Long, Workspace> workspacesById,
                                                               Map<Long, DataApi> apisById,
                                                               Map<Long, ApiVersion> versionsById) {
        Map<String, ApiVersion> routes = new HashMap<>();
        for (ApiVersion ver : versionsById.values()) {
            if (!"PUBLISHED".equals(ver.getStatus()) && !"DEPRECATED".equals(ver.getStatus())) {
                continue;
            }
            DataApi api = apisById.get(ver.getApiId());
            if (api == null) {
                continue;
            }
            Workspace ws = workspacesById.get(api.getWorkspaceId());
            if (ws == null || !"ACTIVE".equals(ws.getStatus())) {
                continue;
            }
            routes.put(routeKey(ws.getCode(), api.getHttpMethod(), api.getApiPath(), ver.getVersionTag()), ver);
        }
        return Collections.unmodifiableMap(routes);
    }
}
