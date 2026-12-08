package com.dataapi.controlplane.web;

import cn.dev33.satoken.stp.StpUtil;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.service.DataApiService;
import com.dataapi.controlplane.service.DataApiService.DryRunResponse;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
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

    @Data
    public static class CreateApiReq {
        private Long workspaceId;
        private String code;
        private String name;
        private String description;
        private String httpMethod;
        private String apiPath;
        private String accessLevel;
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
        private String guardrailConfig;
        private String cacheConfig;
        private String maskingRules;
    }

    @GetMapping("/workspaces/{workspaceId}/apis")
    public ApiResponse<List<DataApi>> listApis(@PathVariable Long workspaceId) {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.listApis(workspaceId));
    }

    @PostMapping("/apis")
    public ApiResponse<DataApi> createApi(@RequestBody CreateApiReq req) {
        long operatorId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.createApi(
                req.getWorkspaceId(), req.getCode(), req.getName(), req.getDescription(),
                req.getHttpMethod(), req.getApiPath(), req.getAccessLevel(), operatorId));
    }

    @GetMapping("/apis/{apiId}/versions")
    public ApiResponse<List<ApiVersion>> listVersions(@PathVariable Long apiId) {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.listVersions(apiId));
    }

    @PostMapping("/apis/{apiId}/versions")
    public ApiResponse<ApiVersion> createDraftVersion(@PathVariable Long apiId,
                                                      @RequestBody CreateVersionReq req) {
        long operatorId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.createDraftVersion(
                apiId, req.getDatasourceId(), req.getVersionTag(), req.getQueryMode(),
                req.getDatasetName(), req.getWizardConfig(), req.getQueryTemplate(),
                req.getParamSchema(), req.getGuardrailConfig(), req.getCacheConfig(),
                req.getMaskingRules(), operatorId));
    }

    @PostMapping("/api-versions/{versionId}/publish")
    public ApiResponse<ApiVersion> publishVersion(@PathVariable Long versionId) {
        long operatorId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.publishVersion(versionId, operatorId));
    }

    @PostMapping("/api-versions/{versionId}/dry-run")
    public ApiResponse<DryRunResponse> dryRun(@PathVariable Long versionId,
                                              @RequestBody(required = false) Map<String, Object> params) {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), dataApiService.dryRun(versionId, params));
    }
}
