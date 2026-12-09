package com.dataapi.controlplane.web;

import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.service.DatasourceDiscoveryService;
import com.dataapi.controlplane.service.DatasourceDiscoveryService.DiscoveryResult;
import com.dataapi.controlplane.service.DatasourceService;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.entity.PhysicalEndpoint;
import com.dataapi.domain.entity.SysUser;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/console-api/v1")
@RequiredArgsConstructor
public class ConsoleDatasourceController {

    private final DatasourceService datasourceService;
    private final DatasourceDiscoveryService discoveryService;
    private final AuthorizationService authz;

    @Data
    public static class UpdatePhysicalEndpointReq {
        private Integer maxClusterConcurrent;
        private Integer maxClusterQps;
        private Integer dryRunMaxConcurrent;
        private Integer maxQueryExecutionMs;
        private String status;
    }

    @Data
    public static class CreateDatasourceReq {
        private Long workspaceId;
        private String code;
        private String name;
        private String type;
        private EndpointConfig endpointConfig;
        private String username;
        private String password;
        private List<String> allowedDatasets;
        private BudgetConfig budgetConfig;
    }

    @Data
    public static class DiscoverMysqlReq {
        private Long workspaceId;
        private Long datasourceId;
        private EndpointConfig endpointConfig;
        private String username;
        private String password;
    }

    @Data
    public static class UpdateDatasourceReq {
        private String name;
        private EndpointConfig endpointConfig;
        private String username;
        private String password;
        private List<String> allowedDatasets;
        private BudgetConfig budgetConfig;
    }

    @PostMapping("/datasources/discover-mysql")
    public ApiResponse<DiscoveryResult> discoverMysql(@RequestBody DiscoverMysqlReq req) {
        if (req.getDatasourceId() != null) {
            authz.requireDatasourceRole(req.getDatasourceId(), AuthorizationService.DEV_OR_ADMIN);
        } else {
            authz.requireWorkspaceRole(req.getWorkspaceId(), AuthorizationService.DEV_OR_ADMIN);
        }
        SysUser user = authz.requireConsoleUser();
        return ApiResponse.ok(UUID.randomUUID().toString(), discoveryService.discoverMySql(
                req.getDatasourceId(), req.getEndpointConfig(), req.getUsername(), req.getPassword(), user.getId()));
    }

    @GetMapping("/physical-endpoints")
    public ApiResponse<List<PhysicalEndpoint>> listPhysicalEndpoints(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        Set<Long> allowedWorkspaceIds = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                datasourceService.listPhysicalEndpoints(allowedWorkspaceIds));
    }

    @PutMapping("/physical-endpoints/{id}")
    public ApiResponse<PhysicalEndpoint> updatePhysicalEndpoint(@PathVariable Long id,
                                                                @RequestBody UpdatePhysicalEndpointReq req) {
        authz.requireSuperAdminConsole();
        return ApiResponse.ok(UUID.randomUUID().toString(), datasourceService.updatePhysicalEndpoint(
                id, req.getMaxClusterConcurrent(), req.getMaxClusterQps(), req.getDryRunMaxConcurrent(),
                req.getMaxQueryExecutionMs(), req.getStatus()));
    }

    @GetMapping("/workspaces/{workspaceId}/datasources")
    public ApiResponse<List<DatasourceEntity>> listDatasources(@PathVariable Long workspaceId) {
        authz.requireWorkspaceRole(workspaceId, AuthorizationService.ANY_MEMBER);
        List<DatasourceEntity> list = datasourceService.listByWorkspace(workspaceId);
        list.forEach(ds -> ds.setSecretCiphertext(null));
        return ApiResponse.ok(UUID.randomUUID().toString(), list);
    }

    @PostMapping("/datasources")
    public ApiResponse<DatasourceEntity> createDatasource(@RequestBody CreateDatasourceReq req) {
        SysUser user = authz.requireWorkspaceRole(req.getWorkspaceId(), AuthorizationService.DEV_OR_ADMIN);
        DatasourceEntity created = datasourceService.create(
                req.getWorkspaceId(), req.getCode(), req.getName(), req.getType(),
                req.getEndpointConfig(), req.getUsername(), req.getPassword(),
                req.getAllowedDatasets(), req.getBudgetConfig(), user.getId());
        created.setSecretCiphertext(null);
        return ApiResponse.ok(UUID.randomUUID().toString(), created);
    }

    @PostMapping("/datasources/{id}/status/{status}")
    public ApiResponse<DatasourceEntity> updateDatasourceStatus(@PathVariable Long id, @PathVariable String status) {
        authz.requireDatasourceRole(id, AuthorizationService.ADMIN_ONLY);
        return ApiResponse.ok(UUID.randomUUID().toString(), datasourceService.updateStatus(id, status));
    }

    @PutMapping("/datasources/{id}")
    public ApiResponse<DatasourceEntity> updateDatasource(@PathVariable Long id,
                                                          @RequestBody UpdateDatasourceReq req) {
        authz.requireDatasourceRole(id, AuthorizationService.DEV_OR_ADMIN);
        DatasourceEntity updated = datasourceService.update(
                id, req.getName(), req.getEndpointConfig(), req.getUsername(),
                req.getPassword(), req.getAllowedDatasets(), req.getBudgetConfig());
        updated.setSecretCiphertext(null);
        return ApiResponse.ok(UUID.randomUUID().toString(), updated);
    }
}
