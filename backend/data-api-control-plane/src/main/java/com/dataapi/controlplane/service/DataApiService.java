package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.masking.MaskingService;
import com.dataapi.common.masking.MaskingService.MaskingDiagnostic;
import com.dataapi.common.masking.MaskingService.MaskingResult;
import com.dataapi.common.masking.MaskingService.MaskingRule;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.datasource.executor.ElasticsearchQueryExecutor;
import com.dataapi.datasource.executor.MySqlExecutionTracker;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.model.DatasourceModels.*;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.PhysicalEndpoint;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.dataapi.domain.mapper.PhysicalEndpointMapper;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Manages Data API route identity, immutable API Versions, publishing with static dataset extraction,
 * and strictly masked Dry-Run execution (zero raw PII exposure).
 */
@Service
@RequiredArgsConstructor
public class DataApiService {

    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final DatasourceMapper datasourceMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    private final DatasourcePoolManager poolManager;
    private final MySqlQueryExecutor mySqlExecutor;
    private final ElasticsearchQueryExecutor esExecutor;
    private final SqlSecurityAuditor sqlAuditor;
    private final MaskingService maskingService;
    private final TransactionalSyncPublisher syncPublisher;
    private final ObjectMapper objectMapper;

    @Value("${data-api.dry-run.max-timeout-ms:5000}")
    private int dryRunMaxTimeoutMs;

    @Value("${data-api.dry-run.max-rows:100}")
    private int dryRunMaxRows;

    @Data
    @Builder
    public static class DryRunResponse {
        private List<Map<String, Object>> rows;
        private List<MaskingDiagnostic> maskingDiagnostics;
        private String renderedQuery;
        private long queryLatencyMs;
    }

    public List<DataApi> listApis(Long workspaceId) {
        return dataApiMapper.selectList(new LambdaQueryWrapper<DataApi>()
                .eq(DataApi::getWorkspaceId, workspaceId)
                .orderByDesc(DataApi::getId));
    }

    public List<ApiVersion> listVersions(Long apiId) {
        return apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .eq(ApiVersion::getApiId, apiId)
                .orderByDesc(ApiVersion::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi createApi(Long workspaceId, String code, String name, String description,
                             String httpMethod, String apiPath, String accessLevel, Long operatorId) {
        DataApi api = new DataApi();
        api.setWorkspaceId(workspaceId);
        api.setCode(code);
        api.setName(name);
        api.setDescription(description);
        api.setHttpMethod(httpMethod.toUpperCase(Locale.ROOT));
        api.setApiPath(apiPath.startsWith("/") ? apiPath : "/" + apiPath);
        api.setAccessLevel(accessLevel != null ? accessLevel : "RESTRICTED");
        api.setDriftStatus("NORMAL");
        api.setCreatedBy(operatorId);
        dataApiMapper.insert(api);
        return api;
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi updateApiMetadata(Long apiId, String name, String description, String httpMethod, String apiPath) {
        DataApi api = requireApi(apiId);
        if (api.getFirstPublishedAt() != null) {
            if ((httpMethod != null && !api.getHttpMethod().equalsIgnoreCase(httpMethod))
                    || (apiPath != null && !api.getApiPath().equals(apiPath))) {
                throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                        "Route identity (httpMethod, apiPath) is frozen after first publish");
            }
        } else {
            if (httpMethod != null) api.setHttpMethod(httpMethod.toUpperCase(Locale.ROOT));
            if (apiPath != null) api.setApiPath(apiPath.startsWith("/") ? apiPath : "/" + apiPath);
        }
        if (name != null) api.setName(name);
        if (description != null) api.setDescription(description);
        dataApiMapper.updateById(api);
        return api;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion createDraftVersion(Long apiId, Long datasourceId, String versionTag, String queryMode,
                                         String datasetName, String wizardConfigJson, String queryTemplate,
                                         String paramSchemaJson, String guardrailConfigJson, String cacheConfigJson,
                                         String maskingRulesJson, Long operatorId) {
        requireApi(apiId);
        DatasourceEntity ds = requireDatasource(datasourceId);
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
        Set<String> referenced = extractAndValidateDatasets(ds.getType(), queryMode, datasetName, queryTemplate, allowed);

        ApiVersion ver = new ApiVersion();
        ver.setApiId(apiId);
        ver.setDatasourceId(datasourceId);
        ver.setVersionTag(versionTag);
        ver.setStatus("DRAFT");
        ver.setQueryMode(queryMode.toUpperCase(Locale.ROOT));
        ver.setDatasetName(datasetName);
        ver.setReferencedDatasets(toJson(new ArrayList<>(referenced)));
        ver.setWizardConfig(wizardConfigJson);
        ver.setQueryTemplate(queryTemplate);
        ver.setParamSchema(paramSchemaJson);
        ver.setGuardrailConfig(guardrailConfigJson != null ? guardrailConfigJson : toJson(new GuardrailConfig()));
        ver.setCacheConfig(cacheConfigJson != null ? cacheConfigJson : toJson(new CacheConfig()));
        ver.setCacheEpoch(1L);
        ver.setMaskingRules(maskingRulesJson);
        ver.setCreatedBy(operatorId);
        apiVersionMapper.insert(ver);
        return ver;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion publishVersion(Long versionId, Long operatorId) {
        ApiVersion ver = apiVersionMapper.selectById(versionId);
        if (ver == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found: " + versionId);
        }
        if (!"DRAFT".equals(ver.getStatus())) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION, "Only DRAFT versions can be published");
        }
        // Lock the Datasource row FOR UPDATE so concurrent Datasource updates cannot race with first publish
        DatasourceEntity ds = datasourceMapper.selectByIdForUpdate(ver.getDatasourceId());
        if (ds == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + ver.getDatasourceId());
        }
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
        Set<String> referenced = extractAndValidateDatasets(ds.getType(), ver.getQueryMode(),
                ver.getDatasetName(), ver.getQueryTemplate(), allowed);

        ver.setReferencedDatasets(toJson(new ArrayList<>(referenced)));
        ver.setStatus("PUBLISHED");
        ver.setPublishedAt(LocalDateTime.now());
        ver.setPublishedBy(operatorId);
        apiVersionMapper.updateById(ver);

        DataApi api = requireApi(ver.getApiId());
        if (api.getFirstPublishedAt() == null) {
            api.setFirstPublishedAt(ver.getPublishedAt());
            dataApiMapper.updateById(api);
        }

        syncPublisher.recordAndSchedulePublish("API_VERSION", ver.getId(), "UPSERT");
        return ver;
    }

    /**
     * Strictly masked Dry-Run (<= 5s timeout, <= 100 rows, zero raw PII exposure).
     */
    public DryRunResponse dryRun(Long versionId, Map<String, Object> params) {
        ApiVersion ver = apiVersionMapper.selectById(versionId);
        if (ver == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found: " + versionId);
        }
        DatasourceEntity ds = requireDatasource(ver.getDatasourceId());
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));

        GuardrailConfig guardrails = fromJson(ver.getGuardrailConfig(), GuardrailConfig.class);
        guardrails.setQueryTimeoutMs(Math.min(
                guardrails.getQueryTimeoutMs() != null ? guardrails.getQueryTimeoutMs() : dryRunMaxTimeoutMs,
                dryRunMaxTimeoutMs));
        guardrails.setMaxPageSize(Math.min(
                guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : dryRunMaxRows,
                dryRunMaxRows));

        Map<String, Object> safeParams = new HashMap<>(params != null ? params : Map.of());
        safeParams.put("pageSize", Math.min(
                safeParams.get("pageSize") != null ? Integer.parseInt(String.valueOf(safeParams.get("pageSize"))) : 20,
                dryRunMaxRows));

        PhysicalEndpoint pe = physicalEndpointMapper.selectById(ds.getPhysicalEndpointId());
        int physicalCap = pe != null && pe.getMaxClusterConcurrent() != null ? pe.getMaxClusterConcurrent() : 40;
        int dryRunCap = pe != null && pe.getDryRunMaxConcurrent() != null ? pe.getDryRunMaxConcurrent() : 4;
        String dryRunId = "dryrun-" + UUID.randomUUID();
        MySqlExecutionTracker mysqlTracker = new MySqlExecutionTracker(dryRunId);
        // Count Dry-Run inside the Physical Endpoint's global concurrency budget AND enforce real origin cancel+confirm!
        QueryExecutionResult execResult = concurrencyLeaseManager.executeBounded(
                ds.getPhysicalEndpointId(), physicalCap,
                -ds.getPhysicalEndpointId(), dryRunCap,
                dryRunMaxTimeoutMs, dryRunMaxTimeoutMs,
                () -> {
                    if ("MYSQL".equalsIgnoreCase(ds.getType())) {
                        var pool = poolManager.getOrCreateMySqlPool(ds, Math.max(2, dryRunCap));
                        if ("WIZARD".equalsIgnoreCase(ver.getQueryMode())) {
                            WizardConfig wizard = fromJson(ver.getWizardConfig(), WizardConfig.class);
                            return mySqlExecutor.executeWizard(pool, wizard, safeParams, allowed, guardrails, dryRunMaxTimeoutMs, mysqlTracker);
                        }
                        return mySqlExecutor.executeTemplate(pool, ver.getQueryTemplate(), safeParams, allowed, guardrails, dryRunMaxTimeoutMs, mysqlTracker);
                    } else {
                        var esClient = poolManager.getOrCreateEsClient(ds);
                        if ("WIZARD".equalsIgnoreCase(ver.getQueryMode())) {
                            WizardConfig wizard = fromJson(ver.getWizardConfig(), WizardConfig.class);
                            return esExecutor.executeWizard(esClient, wizard, safeParams, allowed, guardrails, dryRunId);
                        }
                        return esExecutor.executeTemplate(esClient, ver.getDatasetName(), ver.getQueryTemplate(),
                                safeParams, allowed, guardrails, dryRunId);
                    }
                },
                () -> {
                    if ("MYSQL".equalsIgnoreCase(ds.getType())) {
                        mysqlTracker.cancelOnOrigin();
                    } else {
                        var esClient = poolManager.getOrCreateEsClient(ds);
                        esExecutor.cancelAndConfirmByOpaqueId(esClient, dryRunId);
                    }
                },
                () -> {
                    if ("MYSQL".equalsIgnoreCase(ds.getType())) {
                        return mysqlTracker.confirmOriginTerminated();
                    }
                    var esClient = poolManager.getOrCreateEsClient(ds);
                    return esExecutor.cancelAndConfirmByOpaqueId(esClient, dryRunId);
                });

        List<MaskingRule> rules = parseMaskingRules(ver.getMaskingRules());
        MaskingResult masked = maskingService.apply(execResult.getRows(), rules);
        return DryRunResponse.builder()
                .rows(masked.getRows())
                .maskingDiagnostics(masked.getDiagnostics())
                .renderedQuery(execResult.getRenderedQuery())
                .queryLatencyMs(execResult.getQueryLatencyMs())
                .build();
    }

    private Set<String> extractAndValidateDatasets(String dsType, String queryMode,
                                                   String datasetName, String queryTemplate,
                                                   Set<String> allowedDatasets) {
        if ("MYSQL".equalsIgnoreCase(dsType)) {
            if ("WIZARD".equalsIgnoreCase(queryMode)) {
                Set<String> refs = Set.of(datasetName);
                sqlAuditor.validateDatasetWhitelist(refs, allowedDatasets);
                return refs;
            } else {
                sqlAuditor.rejectRawInterpolation(queryTemplate);
                // Strip dynamic XML tags (<if>, <foreach>, <where>) for static table extraction check
                String staticSql = queryTemplate.replaceAll("<[^>]+>", " ").replaceAll("#\\{[^}]+}", "?");
                return sqlAuditor.auditAndExtractTables(staticSql, allowedDatasets);
            }
        } else {
            esExecutor.validateIndexAllowed(datasetName, allowedDatasets);
            return Set.of(datasetName);
        }
    }

    private DataApi requireApi(Long apiId) {
        DataApi api = dataApiMapper.selectById(apiId);
        if (api == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Data API not found: " + apiId);
        }
        return api;
    }

    private DatasourceEntity requireDatasource(Long dsId) {
        DatasourceEntity ds = datasourceMapper.selectById(dsId);
        if (ds == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + dsId);
        }
        return ds;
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
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid JSON payload: " + e.getMessage());
        }
    }

    private List<String> fromJsonList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<MaskingRule> parseMaskingRules(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}
