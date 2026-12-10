package com.dataapi.dataplane.sync;

import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import com.dataapi.domain.sync.MetadataSyncEvent;
import com.dataapi.domain.sync.RuntimeSnapshot;
import com.dataapi.governance.resilience.OrthogonalResilienceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.dataapi.common.model.ApiResponse;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages Data Plane cold-start consistent snapshot bootstrap, strictly contiguous watermark advancement,
 * apply-before-renew 60s staleness lease, Readiness probe transitions, and L1 cache invalidation (ADR-0008).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContiguousWatermarkSyncManager {

    private final ConsistentSnapshotLoader snapshotLoader;
    private final MetadataChangeLogMapper changeLogMapper;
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
    private final DatasourcePoolManager poolManager;
    private final OrthogonalResilienceManager resilienceManager;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    @Value("${data-api.sync.max-snapshot-staleness-ms:60000}")
    private long maxSnapshotStalenessMs;

    private final AtomicReference<RuntimeSnapshot> snapshotRef = new AtomicReference<>(RuntimeSnapshot.empty());
    private final Queue<MetadataSyncEvent> bootstrapBuffer = new ConcurrentLinkedQueue<>();
    private final Object applyLock = new Object();

    private volatile boolean bootstrapped = false;
    private volatile long lastAppliedVerifiedAtMs = 0L;

    @Value("${data-api.cache.l1-max-entries:10000}")
    private long l1MaxEntries;

    private Cache<String, L1CacheEntry> l1ResponseCache;

    public record L1CacheEntry(ApiResponse<?> response, long ttlMillis) {}

    @PostConstruct
    public void initializeL1Cache() {
        l1ResponseCache = Caffeine.newBuilder()
                .maximumSize(l1MaxEntries)
                .expireAfter(new Expiry<String, L1CacheEntry>() {
                    @Override
                    public long expireAfterCreate(String key, L1CacheEntry value, long currentTime) {
                        return TimeUnit.MILLISECONDS.toNanos(Math.max(1L, value.ttlMillis()));
                    }

                    @Override
                    public long expireAfterUpdate(String key, L1CacheEntry value, long currentTime,
                                                  long currentDuration) {
                        return TimeUnit.MILLISECONDS.toNanos(Math.max(1L, value.ttlMillis()));
                    }

                    @Override
                    public long expireAfterRead(String key, L1CacheEntry value, long currentTime,
                                                long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    public Cache<String, L1CacheEntry> getL1ResponseCache() {
        return l1ResponseCache;
    }

    public RuntimeSnapshot currentSnapshot() {
        return snapshotRef.get();
    }

    public boolean isLeaseHealthy() {
        return bootstrapped && (System.currentTimeMillis() - lastAppliedVerifiedAtMs) <= maxSnapshotStalenessMs;
    }

    /**
     * Cold-start bootstrap: stays REFUSING_TRAFFIC until consistent REPEATABLE READ snapshot +
     * ordered catch-up of all committed changes + buffered Pub/Sub events complete (ADR-0008).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void coldStartBootstrap() {
        if (bootstrapped) {
            return;
        }
        AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.REFUSING_TRAFFIC);
        synchronized (applyLock) {
            if (bootstrapped) {
                return;
            }
            try {
                RuntimeSnapshot initial = snapshotLoader.loadConsistentSnapshot();
                snapshotRef.set(initial);
                log.info("Cold-start loaded consistent metadata snapshot at version={}", initial.getVersion());

                // Catch up any changes committed after REPEATABLE READ snapshot started
                catchUpFromChangeLogLocked();

                // Drain Pub/Sub events buffered while loading
                MetadataSyncEvent buffered;
                while ((buffered = bootstrapBuffer.poll()) != null) {
                    applyEventLocked(buffered);
                }

                lastAppliedVerifiedAtMs = System.currentTimeMillis();
                bootstrapped = true;
                AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);
                log.info("Data Plane cold-start complete at version={}; Readiness=ACCEPTING_TRAFFIC",
                        snapshotRef.get().getVersion());
            } catch (Exception e) {
                log.error("Data Plane cold-start bootstrap failed; keeping Readiness=REFUSING_TRAFFIC", e);
            }
        }
    }

    public void onPubSubMessage(String jsonPayload) {
        try {
            MetadataSyncEvent event = objectMapper.readValue(jsonPayload, MetadataSyncEvent.class);
            if (!bootstrapped) {
                bootstrapBuffer.add(event);
                return;
            }
            synchronized (applyLock) {
                applyEventLocked(event);
            }
        } catch (Exception e) {
            log.warn("Failed to process Pub/Sub sync message: {}", jsonPayload, e);
        }
    }

    /**
     * 10s reconciliation loop: applies any missed contiguous versions and renews lastAppliedVerifiedAtMs
     * ONLY after successfully applying up to the latest committed change log entry.
     */
    @Scheduled(fixedDelayString = "${data-api.sync.reconciliation-interval-ms:10000}")
    public void reconcileAndMonitorLease() {
        synchronized (applyLock) {
            if (!bootstrapped) {
                coldStartBootstrap();
                return;
            }
            try {
                catchUpFromChangeLogLocked();
                lastAppliedVerifiedAtMs = System.currentTimeMillis();
                AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);
            } catch (Exception e) {
                log.error("Metadata reconciliation failed; current staleness={}ms",
                        System.currentTimeMillis() - lastAppliedVerifiedAtMs, e);
                if (!isLeaseHealthy()) {
                    AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.REFUSING_TRAFFIC);
                    log.error("Snapshot staleness lease EXPIRED (> {}ms); Readiness=REFUSING_TRAFFIC", maxSnapshotStalenessMs);
                }
            }
        }
    }

    private void applyEventLocked(MetadataSyncEvent event) {
        long localVersion = snapshotRef.get().getVersion();
        if (event.getVersion() == null || event.getVersion() <= localVersion) {
            return; // idempotent
        }
        if (event.getVersion() == localVersion + 1) {
            applySingleChangeLocked(event.getVersion(), event.getDomain(), event.getTargetId(), event.getOperation());
            lastAppliedVerifiedAtMs = System.currentTimeMillis();
        } else {
            // Version gap detected (e.g., missed v42, received v43): NEVER skip! Catch up contiguously.
            log.warn("Detected metadata sync version gap: local={} incoming={}; triggering contiguous catch-up",
                    localVersion, event.getVersion());
            catchUpFromChangeLogLocked();
            lastAppliedVerifiedAtMs = System.currentTimeMillis();
        }
    }

    private void catchUpFromChangeLogLocked() {
        long localVersion = snapshotRef.get().getVersion();
        List<MetadataChangeLog> missing = changeLogMapper.selectAfterVersion(localVersion);
        for (MetadataChangeLog row : missing) {
            long expected = snapshotRef.get().getVersion() + 1;
            if (row.getVersion() != expected) {
                throw new IllegalStateException("Non-contiguous metadata_change_log sequence detected: expected="
                        + expected + " found=" + row.getVersion());
            }
            applySingleChangeLocked(row.getVersion(), row.getDomain(), row.getTargetId(), row.getOperation());
        }
    }

    private void applySingleChangeLocked(long newVersion, String domain, Long targetId, String operation) {
        RuntimeSnapshot cur = snapshotRef.get();
        RuntimeSnapshot.RuntimeSnapshotBuilder builder = cur.toBuilder().version(newVersion);

        switch (domain) {
            case "WORKSPACE" -> {
                Map<Long, Workspace> byId = new HashMap<>(cur.getWorkspacesById());
                Map<String, Workspace> byCode = new HashMap<>(cur.getWorkspacesByCode());
                Workspace workspace = workspaceMapper.selectById(targetId);
                Workspace old = byId.get(targetId);
                if (old != null) byCode.remove(old.getCode());
                if (workspace == null || "DELETE".equals(operation)) {
                    byId.remove(targetId);
                } else {
                    byId.put(targetId, workspace);
                    byCode.put(workspace.getCode(), workspace);
                }
                builder.workspacesById(Collections.unmodifiableMap(byId))
                        .workspacesByCode(Collections.unmodifiableMap(byCode))
                        .publishedRoutes(RuntimeSnapshot.buildPublishedRoutes(byId, cur.getApisById(),
                                cur.getApiVersionsById()));
            }
            case "PHYSICAL_ENDPOINT" -> {
                Map<Long, PhysicalEndpoint> map = new HashMap<>(cur.getPhysicalEndpointsById());
                PhysicalEndpoint pe = physicalEndpointMapper.selectById(targetId);
                if (pe == null || "DELETE".equals(operation)) map.remove(targetId); else map.put(targetId, pe);
                builder.physicalEndpointsById(Collections.unmodifiableMap(map));
            }
            case "DATASOURCE" -> {
                Map<Long, DatasourceEntity> map = new HashMap<>(cur.getDatasourcesById());
                DatasourceEntity ds = datasourceMapper.selectById(targetId);
                if (ds == null || "DELETE".equals(operation)) {
                    map.remove(targetId);
                    poolManager.evict(targetId);
                } else {
                    map.put(targetId, ds);
                }
                // Narrowing whitelist / datasource change immediately invalidates L1 cache
                l1ResponseCache.invalidateAll();
                resilienceManager.invalidate("DATASOURCE", targetId);
                builder.datasourcesById(Collections.unmodifiableMap(map));
            }
            case "API_VERSION" -> {
                Map<Long, ApiVersion> versions = new HashMap<>(cur.getApiVersionsById());
                Map<Long, DataApi> apis = new HashMap<>(cur.getApisById());
                ApiVersion previous = versions.get(targetId);
                ApiVersion ver = apiVersionMapper.selectById(targetId);
                if (ver == null || "DELETE".equals(operation)) {
                    versions.remove(targetId);
                    Long affectedApiId = ver != null ? ver.getApiId() : previous != null ? previous.getApiId() : null;
                    if (affectedApiId != null && versions.values().stream()
                            .noneMatch(version -> affectedApiId.equals(version.getApiId()))) {
                        apis.remove(affectedApiId);
                    }
                } else {
                    versions.put(targetId, ver);
                    DataApi api = dataApiMapper.selectById(ver.getApiId());
                    if (api != null) apis.put(api.getId(), api);
                }
                l1ResponseCache.invalidateAll();
                builder.apisById(Collections.unmodifiableMap(apis))
                        .apiVersionsById(Collections.unmodifiableMap(versions))
                        .publishedRoutes(RuntimeSnapshot.buildPublishedRoutes(cur.getWorkspacesById(), apis, versions));
            }
            case "CONSUMER_APP" -> {
                Map<Long, ConsumerApp> map = new HashMap<>(cur.getConsumerAppsById());
                ConsumerApp app = consumerAppMapper.selectById(targetId);
                if (app == null || "DELETE".equals(operation)) map.remove(targetId); else map.put(targetId, app);
                builder.consumerAppsById(Collections.unmodifiableMap(map));
            }
            case "CREDENTIAL" -> {
                Map<Long, AppCredential> byId = new HashMap<>(cur.getCredentialsById());
                Map<String, AppCredential> byKey = new HashMap<>(cur.getCredentialsByAppKey());
                AppCredential cred = appCredentialMapper.selectById(targetId);
                if (cred == null || "DELETE".equals(operation)) {
                    AppCredential old = byId.remove(targetId);
                    if (old != null) byKey.remove(old.getAppKey());
                } else {
                    byId.put(targetId, cred);
                    byKey.put(cred.getAppKey(), cred);
                }
                builder.credentialsById(Collections.unmodifiableMap(byId))
                        .credentialsByAppKey(Collections.unmodifiableMap(byKey));
            }
            case "SUBSCRIPTION" -> {
                Map<String, Subscription> subs = new HashMap<>(cur.getSubscriptionsByAppAndVersion());
                Subscription sub = subscriptionMapper.selectById(targetId);
                if (sub != null) {
                    subs.put(RuntimeSnapshot.subscriptionKey(sub.getAppId(), sub.getApiVersionId()), sub);
                } else {
                    subs.values().removeIf(s -> targetId.equals(s.getId()));
                }
                builder.subscriptionsByAppAndVersion(Collections.unmodifiableMap(subs));
            }
            case "RATE_LIMIT" -> {
                Map<String, RateLimitPolicy> rls = new HashMap<>(cur.getRateLimitPolicies());
                RateLimitPolicy rl = rateLimitPolicyMapper.selectById(targetId);
                if (rl != null) {
                    String k = RuntimeSnapshot.policyKey(rl.getTargetType(), rl.getTargetId());
                    if (Integer.valueOf(1).equals(rl.getEnabled())) rls.put(k, rl); else rls.remove(k);
                } else {
                    rls.values().removeIf(p -> targetId.equals(p.getId()));
                }
                builder.rateLimitPolicies(Collections.unmodifiableMap(rls));
            }
            case "CIRCUIT_BREAKER" -> {
                Map<String, CircuitBreakerPolicy> cbs = new HashMap<>(cur.getCircuitBreakerPolicies());
                CircuitBreakerPolicy cb = circuitBreakerPolicyMapper.selectById(targetId);
                if (cb != null) {
                    String k = RuntimeSnapshot.policyKey(cb.getTargetType(), cb.getTargetId());
                    // Keep enabled=0 rows in snapshot so OrthogonalResilienceManager treats them as explicitly disabled!
                    cbs.put(k, cb);
                    resilienceManager.invalidate(cb.getTargetType(), cb.getTargetId());
                } else {
                    cbs.values().removeIf(p -> targetId.equals(p.getId()));
                }
                builder.circuitBreakerPolicies(Collections.unmodifiableMap(cbs));
            }
            default -> log.warn("Unknown metadata change domain: {}", domain);
        }
        snapshotRef.set(builder.build());
    }
}
