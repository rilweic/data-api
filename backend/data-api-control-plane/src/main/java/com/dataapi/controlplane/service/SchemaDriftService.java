package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.datasource.metadata.MetadataCollector;
import com.dataapi.datasource.metadata.MetadataCollector.ColumnInfo;
import com.dataapi.datasource.metadata.MetadataCollector.DiscoveredDataset;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasetMetadata;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.DatasetMetadataMapper;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Refreshes Dataset metadata snapshots and detects Schema Drift (dropped columns / type changes).
 * Flags affected Data APIs with DRIFT_DETECTED without ever silently mutating live API Versions.
 */
@Service
@RequiredArgsConstructor
public class SchemaDriftService {

    private final DatasourceMapper datasourceMapper;
    private final DatasetMetadataMapper datasetMetadataMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final DataApiMapper dataApiMapper;
    private final DatasourcePoolManager poolManager;
    private final MetadataCollector metadataCollector;
    private final ObjectMapper objectMapper;

    @Data
    @Builder
    public static class DriftReport {
        private Long datasourceId;
        private int syncedDatasets;
        private List<String> driftedDatasets;
        private List<Long> affectedApiIds;
    }

    @Transactional(rollbackFor = Exception.class)
    public DriftReport syncAndDetectDrift(Long datasourceId) {
        DatasourceEntity ds = datasourceMapper.selectById(datasourceId);
        if (ds == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + datasourceId);
        }
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
        Set<String> allowedLower = allowed.stream().map(SchemaDriftService::lower).collect(Collectors.toSet());
        List<DiscoveredDataset> discovered;
        if ("MYSQL".equalsIgnoreCase(ds.getType())) {
            EndpointConfig ep = fromJson(ds.getEndpointConfig(), EndpointConfig.class);
            var pool = poolManager.getOrCreateMySqlPool(ds, 2);
            discovered = metadataCollector.collectMySql(pool, ep.getDatabase(), allowed);
        } else {
            var esClient = poolManager.getOrCreateEsClient(ds);
            discovered = metadataCollector.collectElasticsearch(esClient, allowed);
        }

        Map<String, DatasetMetadata> existingByName = datasetMetadataMapper.selectList(
                        new LambdaQueryWrapper<DatasetMetadata>().eq(DatasetMetadata::getDatasourceId, datasourceId))
                .stream().collect(Collectors.toMap(DatasetMetadata::getDatasetName, d -> d, (a, b) -> b));
        Map<String, DatasetMetadata> existingByLower = existingByName.entrySet().stream()
                .collect(Collectors.toMap(e -> lower(e.getKey()), Map.Entry::getValue, (a, b) -> b));

        Map<String, Map<String, Object>> driftDetailsByDataset = new LinkedHashMap<>();
        Set<String> discoveredNames = discovered.stream().map(d -> lower(d.getDatasetName()))
                .collect(Collectors.toSet());
        for (Map.Entry<String, DatasetMetadata> entry : existingByLower.entrySet()) {
            String knownDataset = entry.getKey();
            if (allowedLower.contains(knownDataset) && !discoveredNames.contains(knownDataset)) {
                driftDetailsByDataset.put(entry.getValue().getDatasetName(), Map.of("datasetRemoved", true));
            }
        }
        LocalDateTime now = LocalDateTime.now();

        for (DiscoveredDataset item : discovered) {
            DatasetMetadata prev = existingByLower.get(lower(item.getDatasetName()));
            if (prev == null) {
                DatasetMetadata meta = new DatasetMetadata();
                meta.setDatasourceId(datasourceId);
                meta.setDatasetName(item.getDatasetName());
                meta.setDatasetType(item.getDatasetType());
                meta.setSchemaSnapshot(item.getSchemaSnapshotJson());
                meta.setSchemaHash(item.getSchemaHash());
                meta.setSyncedAt(now);
                datasetMetadataMapper.insert(meta);
            } else {
                if (!Objects.equals(prev.getSchemaHash(), item.getSchemaHash())) {
                    Map<String, Object> diff = computeSchemaDiff(prev.getSchemaSnapshot(), item.getColumns());
                    if (!diff.isEmpty()) {
                        driftDetailsByDataset.put(item.getDatasetName(), diff);
                    }
                }
                prev.setDatasetType(item.getDatasetType());
                prev.setSchemaSnapshot(item.getSchemaSnapshotJson());
                prev.setSchemaHash(item.getSchemaHash());
                prev.setSyncedAt(now);
                datasetMetadataMapper.updateById(prev);
            }
        }

        List<Long> affectedApis = new ArrayList<>();
        List<ApiVersion> activeVersions = apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .eq(ApiVersion::getDatasourceId, datasourceId)
                .in(ApiVersion::getStatus, List.of("PUBLISHED", "DEPRECATED")));
        if (!driftDetailsByDataset.isEmpty()) {
            Map<String, Map<String, Object>> driftByLower = driftDetailsByDataset.entrySet().stream()
                    .collect(Collectors.toMap(e -> lower(e.getKey()), Map.Entry::getValue, (a, b) -> b));
            for (ApiVersion ver : activeVersions) {
                List<String> refs = fromJsonList(ver.getReferencedDatasets());
                Map<String, Object> apiDrifts = new LinkedHashMap<>();
                for (String ref : refs) {
                    Map<String, Object> detail = driftByLower.get(lower(ref));
                    if (detail != null) {
                        apiDrifts.put(ref, detail);
                    }
                }
                if (!apiDrifts.isEmpty()) {
                    DataApi api = dataApiMapper.selectById(ver.getApiId());
                    if (api != null) {
                        api.setDriftStatus("DRIFT_DETECTED");
                        api.setDriftDetail(toJson(apiDrifts));
                        dataApiMapper.updateById(api);
                        affectedApis.add(api.getId());
                    }
                }
            }
        }

        for (ApiVersion ver : activeVersions) {
            if (affectedApis.contains(ver.getApiId())) continue;
            DataApi api = dataApiMapper.selectById(ver.getApiId());
            if (api == null || !"DRIFT_DETECTED".equals(api.getDriftStatus())) continue;
            long otherDatasourceVersions = apiVersionMapper.selectCount(new LambdaQueryWrapper<ApiVersion>()
                    .eq(ApiVersion::getApiId, api.getId())
                    .ne(ApiVersion::getDatasourceId, datasourceId)
                    .in(ApiVersion::getStatus, List.of("PUBLISHED", "DEPRECATED")));
            if (otherDatasourceVersions == 0) {
                api.setDriftStatus("NORMAL");
                api.setDriftDetail("{}");
                dataApiMapper.updateById(api);
            }
        }

        ds.setLastHealthCheckAt(now);
        ds.setLastHealthStatus("UP");
        datasourceMapper.updateById(ds);

        return DriftReport.builder()
                .datasourceId(datasourceId)
                .syncedDatasets(discovered.size())
                .driftedDatasets(new ArrayList<>(driftDetailsByDataset.keySet()))
                .affectedApiIds(affectedApis)
                .build();
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private Map<String, Object> computeSchemaDiff(String oldSnapshotJson, List<ColumnInfo> newCols) {
        List<ColumnInfo> oldCols;
        try {
            oldCols = objectMapper.readValue(oldSnapshotJson, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
        Map<String, String> oldTypes = oldCols.stream().collect(Collectors.toMap(ColumnInfo::getName, ColumnInfo::getDataType, (a, b) -> b));
        Map<String, String> newTypes = newCols.stream().collect(Collectors.toMap(ColumnInfo::getName, ColumnInfo::getDataType, (a, b) -> b));

        List<String> removed = new ArrayList<>();
        List<String> typeChanged = new ArrayList<>();
        for (Map.Entry<String, String> e : oldTypes.entrySet()) {
            if (!newTypes.containsKey(e.getKey())) {
                removed.add(e.getKey());
            } else if (!Objects.equals(e.getValue(), newTypes.get(e.getKey()))) {
                typeChanged.add(e.getKey() + ": " + e.getValue() + " -> " + newTypes.get(e.getKey()));
            }
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        if (!removed.isEmpty()) diff.put("removedColumns", removed);
        if (!typeChanged.isEmpty()) diff.put("typeChangedColumns", typeChanged);
        return diff;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T fromJson(String json, Class<T> clazz) {
        try {
            return objectMapper.readValue(json, clazz);
        } catch (Exception e) {
            throw new IllegalStateException(e);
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
}
