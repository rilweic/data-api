package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.masking.MaskingRuleValidator;
import com.dataapi.common.masking.MaskingService;
import com.dataapi.common.masking.MaskingService.MaskingDiagnostic;
import com.dataapi.common.masking.MaskingService.MaskingResult;
import com.dataapi.common.masking.MaskingService.MaskingRule;
import com.dataapi.common.validation.ParamSchemaValidator;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.datasource.executor.ElasticsearchQueryExecutor;
import com.dataapi.datasource.executor.MySqlExecutionTracker;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.model.DatasourceModels.*;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.datasource.security.SqlTemplateGuard;
import com.dataapi.domain.entity.ApiCategory;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.PhysicalEndpoint;
import com.dataapi.domain.mapper.ApiCategoryMapper;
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

    public static final String DEFAULT_CATEGORY = "未分类";

    private final DataApiMapper dataApiMapper;
    private final ApiCategoryMapper apiCategoryMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final DatasourceMapper datasourceMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final PhysicalConcurrencyLeaseManager concurrencyLeaseManager;
    private final DatasourcePoolManager poolManager;
    private final MySqlQueryExecutor mySqlExecutor;
    private final ElasticsearchQueryExecutor esExecutor;
    private final SqlSecurityAuditor sqlAuditor;
    private final MaskingService maskingService;
    private final ParamSchemaValidator paramSchemaValidator;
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
        return listApis(workspaceId, null);
    }

    public List<DataApi> listApis(Long workspaceId, String category) {
        LambdaQueryWrapper<DataApi> qw = new LambdaQueryWrapper<DataApi>()
                .eq(DataApi::getWorkspaceId, workspaceId)
                .orderByDesc(DataApi::getId);
        if (category != null && !category.isBlank()) {
            qw.eq(DataApi::getCategory, category.trim());
        }
        return dataApiMapper.selectList(qw);
    }

    public List<ApiCategory> listCategories() {
        return apiCategoryMapper.selectList(new LambdaQueryWrapper<ApiCategory>()
                .orderByAsc(ApiCategory::getSortOrder)
                .orderByAsc(ApiCategory::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiCategory createCategory(String name, String description, Integer sortOrder, Long operatorId) {
        String normalized = normalizeCategoryName(name);
        if (DEFAULT_CATEGORY.equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "分类名称不能为空或使用保留名称「未分类」");
        }
        String cleanDesc = description != null ? description.trim() : null;
        int order = sortOrder != null ? sortOrder : 100;
        ApiCategory existing = apiCategoryMapper.selectIncludingDeleted(normalized);
        if (existing != null) {
            if (existing.getDeleted() == null || existing.getDeleted() == 0) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "分类「" + normalized + "」已存在");
            }
            apiCategoryMapper.restore(existing.getId(), cleanDesc, order, operatorId);
            return apiCategoryMapper.selectById(existing.getId());
        }
        ApiCategory cat = new ApiCategory();
        cat.setName(normalized);
        cat.setDescription(cleanDesc);
        cat.setSortOrder(order);
        cat.setCreatedBy(operatorId);
        apiCategoryMapper.insert(cat);
        return cat;
    }

    @Transactional(rollbackFor = Exception.class)
    public List<ApiCategory> reorderCategories(List<Long> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty() || orderedIds.size() > 200
                || new HashSet<>(orderedIds).size() != orderedIds.size()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "分类排序必须提交完整且不重复的分类 ID 列表");
        }
        List<ApiCategory> existing = listCategories();
        Set<Long> existingIds = existing.stream().map(ApiCategory::getId).collect(java.util.stream.Collectors.toSet());
        if (existing.size() != orderedIds.size() || !existingIds.equals(new HashSet<>(orderedIds))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "分类排序必须包含当前全部分类");
        }
        for (int i = 0; i < orderedIds.size(); i++) {
            apiCategoryMapper.update(null, new LambdaUpdateWrapper<ApiCategory>()
                    .eq(ApiCategory::getId, orderedIds.get(i))
                    .set(ApiCategory::getSortOrder, (i + 1) * 10));
        }
        return listCategories();
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteCategory(Long categoryId) {
        ApiCategory cat = apiCategoryMapper.selectById(categoryId);
        if (cat == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Category not found: " + categoryId);
        }
        dataApiMapper.update(null, new LambdaUpdateWrapper<DataApi>()
                .eq(DataApi::getCategory, cat.getName())
                .set(DataApi::getCategory, DEFAULT_CATEGORY));
        apiCategoryMapper.deleteById(categoryId);
    }

    public List<ApiVersion> listVersions(Long apiId) {
        return apiVersionMapper.selectList(new LambdaQueryWrapper<ApiVersion>()
                .eq(ApiVersion::getApiId, apiId)
                .orderByDesc(ApiVersion::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi createApi(Long workspaceId, String code, String name, String description,
                             String httpMethod, String apiPath, String accessLevel, Long operatorId) {
        return createApi(workspaceId, code, name, description, null, httpMethod, apiPath, accessLevel, operatorId);
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi createApi(Long workspaceId, String code, String name, String description, String category,
                             String httpMethod, String apiPath, String accessLevel, Long operatorId) {
        String normalizedCategory = ensureCategoryExists(normalizeCategoryName(category), operatorId);
        DataApi api = new DataApi();
        api.setWorkspaceId(workspaceId);
        api.setCode(code);
        api.setName(name);
        api.setDescription(description);
        api.setCategory(normalizedCategory);
        api.setHttpMethod(normalizeHttpMethod(httpMethod));
        api.setApiPath(normalizeApiPath(apiPath));
        api.setAccessLevel(accessLevel != null ? accessLevel : "RESTRICTED");
        api.setDriftStatus("NORMAL");
        api.setCreatedBy(operatorId);
        dataApiMapper.insert(api);
        return api;
    }

    @Transactional(rollbackFor = Exception.class)
    public List<DataApi> batchUpdateCategory(List<Long> apiIds, Long workspaceId, String category, Long operatorId) {
        if (apiIds == null || apiIds.isEmpty() || apiIds.size() > 200) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "批量归类每次支持 1 到 200 个 API");
        }
        String normalizedCategory = ensureCategoryExists(normalizeCategoryName(category), operatorId);
        List<DataApi> updated = new ArrayList<>();
        for (Long apiId : apiIds) {
            DataApi api = requireApi(apiId);
            if (!workspaceId.equals(api.getWorkspaceId())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "批量归类的 API 必须属于同一个 Workspace");
            }
            dataApiMapper.update(null, new LambdaUpdateWrapper<DataApi>()
                    .eq(DataApi::getId, apiId)
                    .set(DataApi::getCategory, normalizedCategory));
            updated.add(requireApi(apiId));
        }
        return updated;
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi updateApiMetadata(Long apiId, String name, String description, String httpMethod, String apiPath) {
        return updateApiMetadata(apiId, name, description, null, httpMethod, apiPath, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public DataApi updateApiMetadata(Long apiId, String name, String description, String category,
                                     String httpMethod, String apiPath, Long operatorId) {
        DataApi api = requireApi(apiId);
        if (api.getFirstPublishedAt() != null) {
            if ((httpMethod != null && !api.getHttpMethod().equalsIgnoreCase(httpMethod))
                    || (apiPath != null && !api.getApiPath().equals(apiPath))) {
                throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                        "Route identity (httpMethod, apiPath) is frozen after first publish");
            }
        } else {
            if (httpMethod != null) api.setHttpMethod(normalizeHttpMethod(httpMethod));
            if (apiPath != null) api.setApiPath(normalizeApiPath(apiPath));
        }
        if (name != null) api.setName(name);
        if (description != null) api.setDescription(description);
        if (category != null) {
            String normalizedCategory = ensureCategoryExists(normalizeCategoryName(category), operatorId);
            api.setCategory(normalizedCategory);
        }
        dataApiMapper.updateById(api);
        return api;
    }

    private String normalizeCategoryName(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_CATEGORY;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "API 分类名称不能超过 64 个字符");
        }
        return trimmed;
    }

    private String ensureCategoryExists(String categoryName, Long operatorId) {
        if (DEFAULT_CATEGORY.equals(categoryName)) {
            return DEFAULT_CATEGORY;
        }
        ApiCategory existing = apiCategoryMapper.selectIncludingDeleted(categoryName);
        if (existing != null) {
            if (existing.getDeleted() != null && existing.getDeleted() != 0) {
                apiCategoryMapper.restore(existing.getId(), existing.getDescription(),
                        existing.getSortOrder() != null ? existing.getSortOrder() : 100, operatorId);
            }
            return existing.getName();
        }
        ApiCategory cat = new ApiCategory();
        cat.setName(categoryName);
        cat.setSortOrder(100);
        cat.setCreatedBy(operatorId);
        apiCategoryMapper.insert(cat);
        return cat.getName();
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion createDraftVersion(Long apiId, Long datasourceId, String versionTag, String queryMode,
                                         String datasetName, String wizardConfigJson, String queryTemplate,
                                         String paramSchemaJson, String guardrailConfigJson, String cacheConfigJson,
                                         String maskingRulesJson, Long operatorId) {
        return createDraftVersion(apiId, datasourceId, versionTag, queryMode, datasetName, wizardConfigJson,
                queryTemplate, paramSchemaJson, null, guardrailConfigJson, cacheConfigJson, maskingRulesJson, operatorId);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion createDraftVersion(Long apiId, Long datasourceId, String versionTag, String queryMode,
                                         String datasetName, String wizardConfigJson, String queryTemplate,
                                         String paramSchemaJson, String responseSchemaJson, String guardrailConfigJson,
                                         String cacheConfigJson, String maskingRulesJson, Long operatorId) {
        DataApi api = requireApi(apiId);
        validateVersionTag(versionTag);
        Long duplicateTag = apiVersionMapper.selectCount(new LambdaQueryWrapper<ApiVersion>()
                .eq(ApiVersion::getApiId, apiId)
                .eq(ApiVersion::getVersionTag, versionTag.trim()));
        if (duplicateTag != null && duplicateTag > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "versionTag 已存在: " + versionTag.trim());
        }
        String normalizedMode = normalizeQueryMode(queryMode);
        List<MaskingRule> normalizedMaskingRules = parseMaskingRules(maskingRulesJson);
        validateJson(paramSchemaJson, "param_schema");
        validateJson(responseSchemaJson, "response_schema");
        DatasourceEntity ds = requireDatasource(datasourceId);
        requireSameWorkspace(api, ds);
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
        Set<String> referenced = extractAndValidateDatasets(ds.getType(), normalizedMode, datasetName, queryTemplate, allowed);

        ApiVersion ver = new ApiVersion();
        ver.setApiId(apiId);
        ver.setDatasourceId(datasourceId);
        ver.setVersionTag(versionTag.trim());
        ver.setStatus("DRAFT");
        ver.setQueryMode(normalizedMode);
        ver.setDatasetName(datasetName);
        ver.setReferencedDatasets(toJson(new ArrayList<>(referenced)));
        ver.setWizardConfig(wizardConfigJson);
        ver.setQueryTemplate(queryTemplate);
        ver.setParamSchema(paramSchemaJson);
        ver.setResponseSchema(responseSchemaJson);
        ver.setGuardrailConfig(guardrailConfigJson != null ? guardrailConfigJson : toJson(new GuardrailConfig()));
        ver.setCacheConfig(cacheConfigJson != null ? cacheConfigJson : toJson(new CacheConfig()));
        ver.setCacheEpoch(1L);
        ver.setMaskingRules(maskingRulesJson != null ? toJson(normalizedMaskingRules) : null);
        ver.setCreatedBy(operatorId);
        apiVersionMapper.insert(ver);
        return ver;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion updateDraftVersion(Long versionId, Long datasourceId, String versionTag, String queryMode,
                                         String datasetName, String wizardConfigJson, String queryTemplate,
                                         String paramSchemaJson, String responseSchemaJson, String guardrailConfigJson,
                                         String cacheConfigJson, String maskingRulesJson) {
        ApiVersion ver = apiVersionMapper.selectByIdForUpdate(versionId);
        if (ver == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found");
        if (!"DRAFT".equals(ver.getStatus())) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION, "Only DRAFT versions can be edited");
        }
        DataApi api = requireApi(ver.getApiId());
        validateVersionTag(versionTag);
        Long duplicateTag = apiVersionMapper.selectCount(new LambdaQueryWrapper<ApiVersion>()
                .eq(ApiVersion::getApiId, ver.getApiId())
                .eq(ApiVersion::getVersionTag, versionTag.trim())
                .ne(ApiVersion::getId, ver.getId()));
        if (duplicateTag != null && duplicateTag > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "versionTag 已存在: " + versionTag.trim());
        }
        String normalizedMode = normalizeQueryMode(queryMode);
        DatasourceEntity ds = requireDatasource(datasourceId);
        requireSameWorkspace(api, ds);
        List<MaskingRule> normalizedMaskingRules = parseMaskingRules(maskingRulesJson);
        validateJson(paramSchemaJson, "param_schema");
        validateJson(responseSchemaJson, "response_schema");
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));
        Set<String> referenced = extractAndValidateDatasets(ds.getType(), normalizedMode, datasetName, queryTemplate, allowed);
        ver.setDatasourceId(datasourceId);
        ver.setVersionTag(versionTag.trim());
        ver.setQueryMode(normalizedMode);
        ver.setDatasetName(datasetName);
        ver.setReferencedDatasets(toJson(new ArrayList<>(referenced)));
        ver.setWizardConfig(wizardConfigJson);
        ver.setQueryTemplate(queryTemplate);
        ver.setParamSchema(paramSchemaJson);
        ver.setResponseSchema(responseSchemaJson);
        ver.setGuardrailConfig(guardrailConfigJson != null ? guardrailConfigJson : toJson(new GuardrailConfig()));
        ver.setCacheConfig(cacheConfigJson != null ? cacheConfigJson : toJson(new CacheConfig()));
        ver.setMaskingRules(maskingRulesJson != null ? toJson(normalizedMaskingRules) : null);
        int updated = apiVersionMapper.update(null, new LambdaUpdateWrapper<ApiVersion>()
                .eq(ApiVersion::getId, versionId)
                .eq(ApiVersion::getStatus, "DRAFT")
                .set(ApiVersion::getDatasourceId, ver.getDatasourceId())
                .set(ApiVersion::getVersionTag, ver.getVersionTag())
                .set(ApiVersion::getQueryMode, ver.getQueryMode())
                .set(ApiVersion::getDatasetName, ver.getDatasetName())
                .set(ApiVersion::getReferencedDatasets, ver.getReferencedDatasets())
                .set(ApiVersion::getWizardConfig, ver.getWizardConfig())
                .set(ApiVersion::getQueryTemplate, ver.getQueryTemplate())
                .set(ApiVersion::getParamSchema, ver.getParamSchema())
                .set(ApiVersion::getResponseSchema, ver.getResponseSchema())
                .set(ApiVersion::getGuardrailConfig, ver.getGuardrailConfig())
                .set(ApiVersion::getCacheConfig, ver.getCacheConfig())
                .set(ApiVersion::getMaskingRules, ver.getMaskingRules()));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION, "Draft changed concurrently; reload and retry");
        }
        return ver;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion changeVersionStatus(Long versionId, String targetStatus) {
        ApiVersion ver = apiVersionMapper.selectByIdForUpdate(versionId);
        if (ver == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found");
        String current = ver.getStatus();
        String target = targetStatus.toUpperCase(Locale.ROOT);
        boolean allowed = switch (target) {
            case "DEPRECATED" -> "PUBLISHED".equals(current);
            case "OFFLINE" -> "PUBLISHED".equals(current) || "DEPRECATED".equals(current);
            case "PUBLISHED" -> "DEPRECATED".equals(current) || "OFFLINE".equals(current);
            default -> false;
        };
        if (!allowed) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION,
                    "Unsupported API Version transition: " + current + " -> " + target);
        }
        int updated = apiVersionMapper.update(null, new LambdaUpdateWrapper<ApiVersion>()
                .eq(ApiVersion::getId, versionId)
                .eq(ApiVersion::getStatus, current)
                .set(ApiVersion::getStatus, target)
                .setSql("cache_epoch = COALESCE(cache_epoch, 1) + 1"));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION, "API Version changed concurrently; reload and retry");
        }
        ver = apiVersionMapper.selectById(versionId);
        syncPublisher.recordAndSchedulePublish("API_VERSION", ver.getId(), "UPSERT");
        return ver;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion clearVersionCache(Long versionId) {
        ApiVersion ver = apiVersionMapper.selectById(versionId);
        if (ver == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found");
        int updated = apiVersionMapper.update(null, new LambdaUpdateWrapper<ApiVersion>()
                .eq(ApiVersion::getId, versionId)
                .setSql("cache_epoch = COALESCE(cache_epoch, 1) + 1"));
        if (updated != 1) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found");
        ver = apiVersionMapper.selectById(versionId);
        syncPublisher.recordAndSchedulePublish("API_VERSION", ver.getId(), "UPSERT");
        return ver;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiVersion publishVersion(Long versionId, Long operatorId) {
        ApiVersion ver = apiVersionMapper.selectByIdForUpdate(versionId);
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
        MaskingRuleValidator.validate(parseMaskingRules(ver.getMaskingRules()));

        ver.setReferencedDatasets(toJson(new ArrayList<>(referenced)));
        ver.setStatus("PUBLISHED");
        ver.setPublishedAt(LocalDateTime.now());
        ver.setPublishedBy(operatorId);
        int updated = apiVersionMapper.update(null, new LambdaUpdateWrapper<ApiVersion>()
                .eq(ApiVersion::getId, versionId)
                .eq(ApiVersion::getStatus, "DRAFT")
                .set(ApiVersion::getReferencedDatasets, ver.getReferencedDatasets())
                .set(ApiVersion::getStatus, "PUBLISHED")
                .set(ApiVersion::getPublishedAt, ver.getPublishedAt())
                .set(ApiVersion::getPublishedBy, operatorId));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.IMMUTABLE_CONTRACT_VIOLATION, "Draft changed concurrently; reload and retry");
        }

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
        if (ds.getStatus() != null && !"ENABLED".equalsIgnoreCase(ds.getStatus())) {
            throw new BusinessException(ErrorCode.DATASOURCE_UNAVAILABLE,
                    "Datasource is not enabled: " + ds.getStatus());
        }
        Set<String> allowed = new LinkedHashSet<>(fromJsonList(ds.getAllowedDatasets()));

        GuardrailConfig guardrails = fromJson(ver.getGuardrailConfig(), GuardrailConfig.class);
        guardrails.setQueryTimeoutMs(Math.min(
                guardrails.getQueryTimeoutMs() != null ? guardrails.getQueryTimeoutMs() : dryRunMaxTimeoutMs,
                dryRunMaxTimeoutMs));
        guardrails.setMaxPageSize(Math.min(
                guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : dryRunMaxRows,
                dryRunMaxRows));

        Map<String, Object> safeParams = new HashMap<>(params != null ? params : Map.of());
        paramSchemaValidator.validateAndApplyDefaults(ver.getParamSchema(), safeParams);
        Object rawPageSize = safeParams.get("pageSize");
        int requestedPageSize = 20;
        if (rawPageSize != null) {
            try {
                requestedPageSize = Integer.parseInt(String.valueOf(rawPageSize));
            } catch (NumberFormatException e) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid pageSize: " + rawPageSize);
            }
            if (requestedPageSize < 1) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "pageSize must be >= 1");
            }
        }
        safeParams.put("pageSize", Math.min(requestedPageSize, dryRunMaxRows));

        PhysicalEndpoint pe = physicalEndpointMapper.selectById(ds.getPhysicalEndpointId());
        int physicalCap = pe != null && pe.getMaxClusterConcurrent() != null ? pe.getMaxClusterConcurrent() : 40;
        int dryRunCap = pe != null && pe.getDryRunMaxConcurrent() != null ? pe.getDryRunMaxConcurrent() : 4;
        int maxOriginExecMs = pe != null && pe.getMaxQueryExecutionMs() != null ? pe.getMaxQueryExecutionMs() : 30000;
        String dryRunId = "dryrun-" + UUID.randomUUID();
        MySqlExecutionTracker mysqlTracker = new MySqlExecutionTracker(
                dryRunId, () -> poolManager.openMySqlControlConnection(ds));
        // Count Dry-Run inside the Physical Endpoint's global concurrency budget AND enforce real origin cancel+confirm!
        QueryExecutionResult execResult = concurrencyLeaseManager.executeBounded(
                ds.getPhysicalEndpointId(), physicalCap,
                -ds.getPhysicalEndpointId(), dryRunCap,
                dryRunMaxTimeoutMs, maxOriginExecMs,
                beforeDispatch -> {
                    if ("MYSQL".equalsIgnoreCase(ds.getType())) {
                        var pool = poolManager.getOrCreateMySqlPool(ds, Math.max(2, dryRunCap));
                        if ("WIZARD".equalsIgnoreCase(ver.getQueryMode())) {
                            WizardConfig wizard = fromJson(ver.getWizardConfig(), WizardConfig.class);
                            return mySqlExecutor.executeWizard(pool, wizard, safeParams, allowed,
                                    guardrails, maxOriginExecMs, mysqlTracker, beforeDispatch);
                        }
                        return mySqlExecutor.executeTemplate(pool, ver.getQueryTemplate(), safeParams, allowed,
                                guardrails, maxOriginExecMs, mysqlTracker, beforeDispatch);
                    } else {
                        var esClient = poolManager.getOrCreateEsClient(ds);
                        if ("WIZARD".equalsIgnoreCase(ver.getQueryMode())) {
                            WizardConfig wizard = fromJson(ver.getWizardConfig(), WizardConfig.class);
                            return esExecutor.executeWizard(esClient, wizard, safeParams, allowed, guardrails, dryRunId, beforeDispatch);
                        }
                        return esExecutor.executeTemplate(esClient, ver.getDatasetName(), ver.getQueryTemplate(),
                                safeParams, allowed, guardrails, dryRunId, beforeDispatch);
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
        if (execResult.getColumns() != null && !execResult.getColumns().isEmpty()) {
            List<String> missing = MaskingRuleValidator.findMissingFields(execResult.getColumns(), rules);
            if (!missing.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Masking Rule 字段未出现在查询结果中，拒绝返回可能未脱敏的数据: " + missing);
            }
        }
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
                if (datasetName == null || datasetName.isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "WIZARD 模式必须指定 Dataset");
                }
                if (datasetName.contains(".") || datasetName.contains("`")) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "WIZARD 模式不支持带 Schema/库名的 Dataset，跨库查询请使用 TEMPLATE 模式");
                }
                Set<String> refs = Set.of(datasetName);
                sqlAuditor.validateDatasetWhitelist(refs, allowedDatasets);
                return refs;
            } else {
                sqlAuditor.rejectRawInterpolation(queryTemplate);
                Set<String> referenced = new LinkedHashSet<>();
                for (String staticSql : SqlTemplateGuard.toStaticSqlVariants(queryTemplate)) {
                    referenced.addAll(sqlAuditor.auditAndExtractTables(staticSql, allowedDatasets));
                }
                return referenced;
            }
        } else {
            esExecutor.validateIndexAllowed(datasetName, allowedDatasets);
            return Set.of(datasetName);
        }
    }

    private void requireSameWorkspace(DataApi api, DatasourceEntity datasource) {
        if (!api.getWorkspaceId().equals(datasource.getWorkspaceId())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Data API and Datasource must belong to the same Workspace");
        }
    }

    private void validateJson(String json, String field) {
        if (json == null || json.isBlank()) return;
        try {
            objectMapper.readTree(json);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid " + field + " JSON");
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
        List<MaskingRule> rules;
        try {
            rules = objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Invalid masking_rules definition: " + e.getMessage());
        }
        if (rules == null) {
            // Historical rows may store the JSON literal "null" to mean "no masking rules".
            return List.of();
        }
        MaskingRuleValidator.validate(rules);
        for (MaskingRule rule : rules) {
            rule.setField(rule.getField().trim());
            rule.setStrategy(rule.getStrategy().trim().toUpperCase(Locale.ROOT));
        }
        return rules;
    }

    private String normalizeHttpMethod(String httpMethod) {
        if (httpMethod == null || httpMethod.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "HTTP method 不能为空");
        }
        String normalized = httpMethod.trim().toUpperCase(Locale.ROOT);
        if (!"GET".equals(normalized) && !"POST".equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "只支持 GET / POST Data API，当前为: " + httpMethod);
        }
        return normalized;
    }

    private String normalizeApiPath(String apiPath) {
        if (apiPath == null || apiPath.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "API path 不能为空");
        }
        String path = apiPath.trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (path.length() > 200 || path.contains("..") || path.contains("//")
                || !path.matches("^/[A-Za-z0-9][A-Za-z0-9/_.-]*$")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "API path 只能包含字母、数字、/、_、-、. 且不能包含 .. 或 //: " + apiPath);
        }
        return path;
    }

    private void validateVersionTag(String versionTag) {
        if (versionTag == null || versionTag.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "versionTag 不能为空");
        }
        if (versionTag.trim().length() > 32
                || !versionTag.trim().matches("^[A-Za-z0-9][A-Za-z0-9._-]*$")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "versionTag 必须以字母或数字开头，仅包含字母、数字、.、_、-，且不超过 32 字符");
        }
    }

    private String normalizeQueryMode(String queryMode) {
        if (queryMode == null || queryMode.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "queryMode 不能为空");
        }
        String normalized = queryMode.trim().toUpperCase(Locale.ROOT);
        if (!"WIZARD".equals(normalized) && !"TEMPLATE".equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "queryMode 只支持 WIZARD / TEMPLATE: " + queryMode);
        }
        return normalized;
    }
}
