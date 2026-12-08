package com.dataapi.dataplane.sync;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import com.dataapi.domain.sync.RuntimeSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Loads a consistent point-in-time full metadata snapshot + corresponding sequence watermark
 * inside a single REPEATABLE READ read-only transaction for Data Plane cold-start bootstrap (ADR-0008).
 */
@Service
@RequiredArgsConstructor
public class ConsistentSnapshotLoader {

    private final MetadataSyncSequenceMapper sequenceMapper;
    private final WorkspaceMapper workspaceMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final DatasourceMapper datasourceMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final AppCredentialMapper appCredentialMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final RateLimitPolicyMapper rateLimitPolicyMapper;
    private final CircuitBreakerPolicyMapper circuitBreakerPolicyMapper;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RuntimeSnapshot loadConsistentSnapshot() {
        Long currentVersion = sequenceMapper.getCurrentVersionReadOnly();
        long watermark = currentVersion != null ? currentVersion : 0L;

        Map<Long, Workspace> wsById = toMap(workspaceMapper.selectList(null), Workspace::getId);
        Map<String, Workspace> wsByCode = wsById.values().stream()
                .collect(Collectors.toMap(Workspace::getCode, Function.identity(), (a, b) -> b));
        Map<Long, PhysicalEndpoint> peById = toMap(physicalEndpointMapper.selectList(null), PhysicalEndpoint::getId);
        Map<Long, DatasourceEntity> dsById = toMap(datasourceMapper.selectList(null), DatasourceEntity::getId);
        Map<Long, DataApi> apisById = toMap(dataApiMapper.selectList(null), DataApi::getId);
        Map<Long, ApiVersion> versById = toMap(apiVersionMapper.selectList(null), ApiVersion::getId);
        Map<Long, ConsumerApp> appsById = toMap(consumerAppMapper.selectList(null), ConsumerApp::getId);
        Map<Long, AppCredential> credsById = toMap(appCredentialMapper.selectList(null), AppCredential::getId);
        Map<String, AppCredential> credsByKey = credsById.values().stream()
                .collect(Collectors.toMap(AppCredential::getAppKey, Function.identity(), (a, b) -> b));

        Map<String, Subscription> subs = new HashMap<>();
        for (Subscription s : subscriptionMapper.selectList(null)) {
            subs.put(RuntimeSnapshot.subscriptionKey(s.getAppId(), s.getApiVersionId()), s);
        }
        Map<String, RateLimitPolicy> rls = new HashMap<>();
        for (RateLimitPolicy p : rateLimitPolicyMapper.selectList(
                new LambdaQueryWrapper<RateLimitPolicy>().eq(RateLimitPolicy::getEnabled, 1))) {
            rls.put(RuntimeSnapshot.policyKey(p.getTargetType(), p.getTargetId()), p);
        }
        Map<String, CircuitBreakerPolicy> cbs = new HashMap<>();
        // Load BOTH enabled=1 and enabled=0 so explicit disable is distinguished from platform default!
        for (CircuitBreakerPolicy p : circuitBreakerPolicyMapper.selectList(null)) {
            cbs.put(RuntimeSnapshot.policyKey(p.getTargetType(), p.getTargetId()), p);
        }

        return RuntimeSnapshot.builder()
                .version(watermark)
                .workspacesById(Collections.unmodifiableMap(wsById))
                .workspacesByCode(Collections.unmodifiableMap(wsByCode))
                .physicalEndpointsById(Collections.unmodifiableMap(peById))
                .datasourcesById(Collections.unmodifiableMap(dsById))
                .apisById(Collections.unmodifiableMap(apisById))
                .apiVersionsById(Collections.unmodifiableMap(versById))
                .publishedRoutes(RuntimeSnapshot.buildPublishedRoutes(wsById, apisById, versById))
                .consumerAppsById(Collections.unmodifiableMap(appsById))
                .credentialsById(Collections.unmodifiableMap(credsById))
                .credentialsByAppKey(Collections.unmodifiableMap(credsByKey))
                .subscriptionsByAppAndVersion(Collections.unmodifiableMap(subs))
                .rateLimitPolicies(Collections.unmodifiableMap(rls))
                .circuitBreakerPolicies(Collections.unmodifiableMap(cbs))
                .build();
    }

    private <T> Map<Long, T> toMap(List<T> items, Function<T, Long> idExtractor) {
        Map<Long, T> map = new HashMap<>();
        if (items != null) {
            for (T item : items) {
                map.put(idExtractor.apply(item), item);
            }
        }
        return map;
    }
}
