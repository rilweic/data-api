package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.datasource.pool.PhysicalEndpointFingerprint;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.PhysicalEndpoint;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.dataapi.domain.mapper.PhysicalEndpointMapper;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Manages logical Datasources and Physical Endpoints, enforcing data-scope freeze once referenced
 * by any recoverable PUBLISHED/DEPRECATED/OFFLINE API Version (narrowing allowed_datasets bumps policyEpoch).
 */
@Service
@RequiredArgsConstructor
public class DatasourceService {

    private final DatasourceMapper datasourceMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final AesGcmCryptoService cryptoService;
    private final TransactionalSyncPublisher syncPublisher;
    private final PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    private final ObjectMapper objectMapper;

    @Value("${data-api.security.aes-key-version:v1}")
    private String aesKeyVersion;

    public List<DatasourceEntity> listByWorkspace(Long workspaceId) {
        return datasourceMapper.selectList(new LambdaQueryWrapper<DatasourceEntity>()
                .eq(DatasourceEntity::getWorkspaceId, workspaceId)
                .orderByDesc(DatasourceEntity::getId));
    }

    public List<PhysicalEndpoint> listPhysicalEndpoints(Set<Long> allowedWorkspaceIds) {
        if (allowedWorkspaceIds == null) {
            return physicalEndpointMapper.selectList(new LambdaQueryWrapper<PhysicalEndpoint>()
                    .orderByAsc(PhysicalEndpoint::getId));
        }
        if (allowedWorkspaceIds.isEmpty()) return List.of();
        List<Long> endpointIds = datasourceMapper.selectList(new LambdaQueryWrapper<DatasourceEntity>()
                        .in(DatasourceEntity::getWorkspaceId, allowedWorkspaceIds))
                .stream().map(DatasourceEntity::getPhysicalEndpointId).distinct().toList();
        if (endpointIds.isEmpty()) return List.of();
        return physicalEndpointMapper.selectList(new LambdaQueryWrapper<PhysicalEndpoint>()
                .in(PhysicalEndpoint::getId, endpointIds)
                .orderByAsc(PhysicalEndpoint::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public PhysicalEndpoint updatePhysicalEndpoint(Long id, Integer maxClusterConcurrent, Integer maxClusterQps,
                                                   Integer dryRunMaxConcurrent, Integer maxQueryExecutionMs,
                                                   String status) {
        PhysicalEndpoint endpoint = physicalEndpointMapper.selectById(id);
        if (endpoint == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Physical Endpoint not found");
        if (maxClusterConcurrent != null && maxClusterConcurrent > 0) endpoint.setMaxClusterConcurrent(maxClusterConcurrent);
        if (maxClusterQps != null && maxClusterQps > 0) endpoint.setMaxClusterQps(maxClusterQps);
        if (dryRunMaxConcurrent != null && dryRunMaxConcurrent > 0) endpoint.setDryRunMaxConcurrent(dryRunMaxConcurrent);
        if (maxQueryExecutionMs != null && maxQueryExecutionMs > 0) endpoint.setMaxQueryExecutionMs(maxQueryExecutionMs);
        if (status != null) {
            if (!Set.of("ENABLED", "DISABLED").contains(status)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Physical Endpoint status must be ENABLED or DISABLED");
            }
            endpoint.setStatus(status);
        }
        physicalEndpointMapper.updateById(endpoint);
        syncPublisher.recordAndSchedulePublish("PHYSICAL_ENDPOINT", endpoint.getId(), "UPSERT");
        return endpoint;
    }

    @Transactional(rollbackFor = Exception.class)
    public DatasourceEntity updateStatus(Long id, String status) {
        DatasourceEntity datasource = datasourceMapper.selectById(id);
        if (datasource == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found");
        if (!Set.of("ENABLED", "DISABLED").contains(status)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Datasource status must be ENABLED or DISABLED");
        }
        datasource.setStatus(status);
        datasourceMapper.updateById(datasource);
        syncPublisher.recordAndSchedulePublish("DATASOURCE", id, "UPSERT");
        return datasource;
    }

    @Transactional(rollbackFor = Exception.class)
    public DatasourceEntity create(Long workspaceId,
                                   String code,
                                   String name,
                                   String type,
                                   EndpointConfig endpointConfig,
                                   String username,
                                   String rawPassword,
                                   List<String> allowedDatasets,
                                   BudgetConfig budgetConfig,
                                   Long operatorId) {
        PhysicalEndpoint physical = findOrCreatePhysicalEndpoint(type, endpointConfig, operatorId);

        DatasourceEntity ds = new DatasourceEntity();
        ds.setWorkspaceId(workspaceId);
        ds.setPhysicalEndpointId(physical.getId());
        ds.setCode(code);
        ds.setName(name);
        ds.setType(type.toUpperCase(Locale.ROOT));
        ds.setEndpointConfig(toJson(endpointConfig));
        ds.setUsername(username);
        if (rawPassword != null && !rawPassword.isEmpty()) {
            ds.setSecretCiphertext(cryptoService.encrypt(rawPassword));
        }
        ds.setSecretKeyVersion(aesKeyVersion);
        ds.setAllowedDatasets(toJson(allowedDatasets != null ? allowedDatasets : List.of()));
        ds.setBudgetConfig(toJson(budgetConfig != null ? budgetConfig : new BudgetConfig()));
        ds.setPolicyEpoch(1L);
        ds.setStatus("ENABLED");
        ds.setCreatedBy(operatorId);
        datasourceMapper.insert(ds);

        syncPublisher.recordAndSchedulePublish("DATASOURCE", ds.getId(), "UPSERT");
        return ds;
    }

    /**
     * Enforces Datasource data-scope freeze:
     * Once referenced by PUBLISHED/DEPRECATED/OFFLINE API Versions, changing physical endpoint, database name,
     * or expanding allowed_datasets is rejected; only credential rotation, pool/timeout tuning,
     * and narrowing allowed_datasets (incrementing policyEpoch) are permitted in place.
     */
    @Transactional(rollbackFor = Exception.class)
    public DatasourceEntity update(Long datasourceId,
                                   String name,
                                   EndpointConfig newEndpointConfig,
                                   String username,
                                   String newRawPassword,
                                   List<String> newAllowedDatasets,
                                   BudgetConfig newBudgetConfig) {
        // Lock the Datasource row FOR UPDATE to serialize against concurrent DataApiService.publishVersion()
        DatasourceEntity existing = datasourceMapper.selectByIdForUpdate(datasourceId);
        if (existing == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + datasourceId);
        }

        boolean freezeReferenced = apiVersionMapper.countFreezeReferencedByDatasource(datasourceId) > 0;
        EndpointConfig oldEndpoint = fromJson(existing.getEndpointConfig(), EndpointConfig.class);
        Set<String> oldAllowed = new LinkedHashSet<>(fromJsonList(existing.getAllowedDatasets()));
        Set<String> nextAllowed = newAllowedDatasets != null ? new LinkedHashSet<>(newAllowedDatasets) : oldAllowed;

        if (freezeReferenced) {
            if (newEndpointConfig != null) {
                String oldFp = PhysicalEndpointFingerprint.compute(existing.getType(), oldEndpoint);
                String newFp = PhysicalEndpointFingerprint.compute(existing.getType(), newEndpointConfig);
                if (!oldFp.equals(newFp)) {
                    throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                            "Cannot change physical endpoint on a Datasource referenced by recoverable API Versions; create a new Datasource and publish a new API Version");
                }
                if ("MYSQL".equalsIgnoreCase(existing.getType())
                        && !Objects.equals(oldEndpoint.getDatabase(), newEndpointConfig.getDatabase())) {
                    throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                            "Cannot change target database on a Datasource referenced by recoverable API Versions; create a new Datasource and publish a new API Version");
                }
            }
            for (String candidate : nextAllowed) {
                if (!oldAllowed.contains(candidate)) {
                    throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                            "Cannot expand allowed_datasets ('" + candidate + "') on a Datasource referenced by recoverable API Versions; create a new Datasource and publish a new API Version");
                }
            }
        } else if (newEndpointConfig != null) {
            // Draft Datasource changed endpoint -> re-bind physicalEndpointId atomically inside the same transaction!
            PhysicalEndpoint rebound = findOrCreatePhysicalEndpoint(existing.getType(), newEndpointConfig, existing.getCreatedBy());
            existing.setPhysicalEndpointId(rebound.getId());
        }

        boolean narrowed = !nextAllowed.containsAll(oldAllowed);
        if (name != null) {
            existing.setName(name);
        }
        if (newEndpointConfig != null) {
            existing.setEndpointConfig(toJson(newEndpointConfig));
        }
        if (username != null) {
            existing.setUsername(username);
        }
        if (newRawPassword != null && !newRawPassword.isEmpty()) {
            existing.setSecretCiphertext(cryptoService.encrypt(newRawPassword));
            existing.setSecretKeyVersion(aesKeyVersion);
        }
        if (newBudgetConfig != null) {
            existing.setBudgetConfig(toJson(newBudgetConfig));
        }
        if (newAllowedDatasets != null) {
            existing.setAllowedDatasets(toJson(new ArrayList<>(nextAllowed)));
        }
        if (narrowed) {
            existing.setPolicyEpoch((existing.getPolicyEpoch() == null ? 1L : existing.getPolicyEpoch()) + 1L);
        }

        datasourceMapper.updateById(existing);
        syncPublisher.recordAndSchedulePublish("DATASOURCE", existing.getId(), "UPSERT");
        return existing;
    }

    private PhysicalEndpoint findOrCreatePhysicalEndpoint(String type, EndpointConfig config, Long operatorId) {
        String fp = PhysicalEndpointFingerprint.compute(type, config);
        PhysicalEndpoint existing = physicalEndpointMapper.selectOne(
                new LambdaQueryWrapper<PhysicalEndpoint>().eq(PhysicalEndpoint::getFingerprint, fp));
        if (existing != null) {
            return existing;
        }
        PhysicalEndpoint created = new PhysicalEndpoint();
        created.setFingerprint(fp);
        created.setType(type.toUpperCase(Locale.ROOT));
        created.setName(fp);
        created.setMaxClusterConcurrent(40);
        created.setMaxClusterQps(500);
        created.setDryRunMaxConcurrent(4);
        created.setMaxQueryExecutionMs(30000);
        created.setStatus("ENABLED");
        created.setCreatedBy(operatorId);
        physicalEndpointMapper.insert(created);
        concurrencyLeaseManager.seedFreshEndpointEpochIfAbsent(created.getId());
        syncPublisher.recordAndSchedulePublish("PHYSICAL_ENDPOINT", created.getId(), "UPSERT");
        return created;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization error", e);
        }
    }

    private <T> T fromJson(String json, Class<T> clazz) {
        try {
            return objectMapper.readValue(json, clazz);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization error", e);
        }
    }

    private List<String> fromJsonList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}
