package com.dataapi.controlplane.web;

import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DataApiService.DryRunResponse;
import com.dataapi.domain.entity.ApiCategory;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.SysUser;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/console-api/v1")
@RequiredArgsConstructor
public class ConsoleDataApiController {

    private final DataApiService dataApiService;
    private final AuthorizationService authz;

    @Data
    public static class CreateApiReq {
        private Long workspaceId;
        private String code;
        private String name;
        private String description;
        private String category;
        private String httpMethod;
        private String apiPath;
        private String accessLevel;
    }

    @Data
    public static class UpdateApiReq {
        private String name;
        private String description;
        private String category;
        private String httpMethod;
        private String apiPath;
    }

    @Data
    public static class BatchUpdateCategoryReq {
        private Long workspaceId;
        private List<Long> apiIds;
        private String category;
    }

    @Data
    public static class CreateCategoryReq {
        private String name;
        private String description;
        private Integer sortOrder;
    }

    @Data
    public static class ReorderCategoriesReq {
        private List<Long> orderedIds;
    }

    @Data
    public static class CreateVersionReq {
        private Long datasourceId;
        private String versionTag;
        private String queryMode;
        private String datasetName;
        private String wizardConfig;
        private String queryTemplate;
        private String paramSchema;
        private String responseSchema;
        private String guardrailConfig;
        private String cacheConfig;
        private String maskingRules;
    }

    @GetMapping("/api-categories")
    public ApiResponse<List<ApiCategory>> listCategories() {
        authz.requireConsoleUser();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.listCategories());
    }

    @PostMapping("/api-categories")
    public ApiResponse<ApiCategory> createCategory(@RequestBody CreateCategoryReq req) {
        SysUser user = authz.requireAnyWorkspaceRole(AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                dataApiService.createCategory(req.getName(), req.getDescription(), req.getSortOrder(), user.getId()));
    }

    @PutMapping("/api-categories/order")
    public ApiResponse<List<ApiCategory>> reorderCategories(@RequestBody ReorderCategoriesReq req) {
        authz.requireAnyWorkspaceRole(AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.reorderCategories(req.getOrderedIds()));
    }

    @DeleteMapping("/api-categories/{categoryId}")
    public ApiResponse<Void> deleteCategory(@PathVariable Long categoryId) {
        authz.requireSuperAdminConsole();
        dataApiService.deleteCategory(categoryId);
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    @GetMapping("/workspaces/{workspaceId}/apis")
    public ApiResponse<List<DataApi>> listApis(@PathVariable Long workspaceId,
                                               @RequestParam(required = false) String category) {
        authz.requireWorkspaceRole(workspaceId, AuthorizationService.ANY_MEMBER);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.listApis(workspaceId, category));
    }

    @PostMapping("/apis")
    public ApiResponse<DataApi> createApi(@RequestBody CreateApiReq req) {
        SysUser user = authz.requireWorkspaceRole(req.getWorkspaceId(), AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.createApi(
                req.getWorkspaceId(), req.getCode(), req.getName(), req.getDescription(), req.getCategory(),
                req.getHttpMethod(), req.getApiPath(), req.getAccessLevel(), user.getId()));
    }

    @PutMapping("/apis/{apiId}")
    public ApiResponse<DataApi> updateApi(@PathVariable Long apiId, @RequestBody UpdateApiReq req) {
        SysUser user = authz.requireApiRole(apiId, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.updateApiMetadata(
                apiId, req.getName(), req.getDescription(), req.getCategory(), req.getHttpMethod(), req.getApiPath(), user.getId()));
    }

    @PutMapping("/apis/batch-category")
    public ApiResponse<List<DataApi>> batchUpdateCategory(@RequestBody BatchUpdateCategoryReq req) {
        SysUser user = authz.requireWorkspaceRole(req.getWorkspaceId(), AuthorizationService.DEV_OR_ADMIN);
        if (req.getApiIds() != null) {
            req.getApiIds().forEach(apiId -> authz.requireApiRole(apiId, AuthorizationService.DEV_OR_ADMIN));
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.batchUpdateCategory(
                req.getApiIds(), req.getWorkspaceId(), req.getCategory(), user.getId()));
    }

    @GetMapping("/apis/{apiId}/versions")
    public ApiResponse<List<ApiVersion>> listVersions(@PathVariable Long apiId) {
        authz.requireApiRole(apiId, AuthorizationService.ANY_MEMBER);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.listVersions(apiId));
    }

    @PostMapping("/apis/{apiId}/versions")
    public ApiResponse<ApiVersion> createDraftVersion(@PathVariable Long apiId,
                                                      @RequestBody CreateVersionReq req) {
        SysUser user = authz.requireApiRole(apiId, AuthorizationService.DEV_OR_ADMIN);
        authz.requireDatasourceRole(req.getDatasourceId(), AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.createDraftVersion(
                apiId, req.getDatasourceId(), req.getVersionTag(), req.getQueryMode(),
                req.getDatasetName(), req.getWizardConfig(), req.getQueryTemplate(),
                req.getParamSchema(), req.getResponseSchema(), req.getGuardrailConfig(), req.getCacheConfig(),
                req.getMaskingRules(), user.getId()));
    }

    @PutMapping("/api-versions/{versionId}")
    public ApiResponse<ApiVersion> updateDraftVersion(@PathVariable Long versionId,
                                                      @RequestBody CreateVersionReq req) {
        authz.requireApiVersionRole(versionId, AuthorizationService.DEV_OR_ADMIN);
        authz.requireDatasourceRole(req.getDatasourceId(), AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.updateDraftVersion(
                versionId, req.getDatasourceId(), req.getVersionTag(), req.getQueryMode(),
                req.getDatasetName(), req.getWizardConfig(), req.getQueryTemplate(),
                req.getParamSchema(), req.getResponseSchema(), req.getGuardrailConfig(), req.getCacheConfig(),
                req.getMaskingRules()));
    }

    @PostMapping("/api-versions/{versionId}/publish")
    public ApiResponse<ApiVersion> publishVersion(@PathVariable Long versionId) {
        SysUser user = authz.requireApiVersionRole(versionId, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.publishVersion(versionId, user.getId()));
    }

    @PostMapping("/api-versions/{versionId}/status/{targetStatus}")
    public ApiResponse<ApiVersion> changeVersionStatus(@PathVariable Long versionId,
                                                       @PathVariable String targetStatus) {
        authz.requireApiVersionRole(versionId, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                dataApiService.changeVersionStatus(versionId, targetStatus));
    }

    @PostMapping("/api-versions/{versionId}/clear-cache")
    public ApiResponse<ApiVersion> clearVersionCache(@PathVariable Long versionId) {
        authz.requireApiVersionRole(versionId, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.clearVersionCache(versionId));
    }

    @PostMapping("/api-versions/{versionId}/dry-run")
    public ApiResponse<DryRunResponse> dryRun(@PathVariable Long versionId,
                                              @RequestBody(required = false) Map<String, Object> params) {
        authz.requireApiVersionRole(versionId, AuthorizationService.DEV_OR_ADMIN);
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.dryRun(versionId, params));
    }
}
