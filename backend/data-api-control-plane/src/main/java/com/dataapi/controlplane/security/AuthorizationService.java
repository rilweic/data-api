package com.dataapi.controlplane.security;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.*;
import com.dataapi.domain.mapper.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Centralized server-side RBAC, Workspace membership, and Consumer App ownership enforcement.
 */
@Service
@RequiredArgsConstructor
public class AuthorizationService {

    public static final Set<String> ADMIN_ONLY = Set.of("WORKSPACE_ADMIN");
    public static final Set<String> DEV_OR_ADMIN = Set.of("WORKSPACE_ADMIN", "API_DEVELOPER");
    public static final Set<String> ANY_MEMBER = Set.of("WORKSPACE_ADMIN", "API_DEVELOPER", "VIEWER");

    public record AuthorizedGovernanceTarget(SysUser operator, Long ownerWorkspaceId, String targetType, Long targetId) {}

    private final SysUserMapper userMapper;
    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final ConsumerAppMapper consumerAppMapper;
    private final AppCredentialMapper appCredentialMapper;
    private final DataApiMapper dataApiMapper;
    private final ApiVersionMapper apiVersionMapper;
    private final DatasourceMapper datasourceMapper;
    private final PhysicalEndpointMapper physicalEndpointMapper;
    private final SubscriptionMapper subscriptionMapper;

    public SysUser requireConsoleUser() {
        SessionScopes.CONSOLE.checkLogin();
        return loadActiveUser(SessionScopes.CONSOLE.getLoginIdAsLong());
    }

    public SysUser requirePortalUser() {
        if (SessionScopes.CONSOLE.isLogin()) {
            return loadActiveUser(SessionScopes.CONSOLE.getLoginIdAsLong());
        }
        SessionScopes.PORTAL.checkLogin();
        return loadActiveUser(SessionScopes.PORTAL.getLoginIdAsLong());
    }

    public boolean isSuperAdmin(SysUser user) {
        return user != null && "SUPER_ADMIN".equalsIgnoreCase(user.getPlatformRole());
    }

    public SysUser requireSuperAdminConsole() {
        SysUser user = requireConsoleUser();
        if (!isSuperAdmin(user)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "SUPER_ADMIN role required");
        }
        return user;
    }

    public SysUser requireAnyWorkspaceRole(Set<String> allowedRoles) {
        SysUser user = requireConsoleUser();
        if (isSuperAdmin(user)) {
            return user;
        }
        boolean matched = workspaceMemberMapper.selectList(
                        new LambdaQueryWrapper<WorkspaceMember>().eq(WorkspaceMember::getUserId, user.getId()))
                .stream()
                .anyMatch(m -> allowedRoles.contains(m.getRole()));
        if (!matched) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Required role in at least one workspace: " + allowedRoles);
        }
        return user;
    }

    public SysUser requireWorkspaceRole(Long workspaceId, Set<String> allowedRoles) {
        SysUser user = requireConsoleUser();
        if (isSuperAdmin(user)) {
            return user;
        }
        if (workspaceId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Workspace scope required");
        }
        WorkspaceMember member = workspaceMemberMapper.selectOne(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getWorkspaceId, workspaceId)
                .eq(WorkspaceMember::getUserId, user.getId()));
        if (member == null || !allowedRoles.contains(member.getRole())) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "Insufficient workspace role for workspaceId=" + workspaceId + "; required=" + allowedRoles);
        }
        return user;
    }

    public SysUser requireDatasourceRole(Long datasourceId, Set<String> allowedRoles) {
        DatasourceEntity ds = datasourceMapper.selectById(datasourceId);
        if (ds == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + datasourceId);
        }
        return requireWorkspaceRole(ds.getWorkspaceId(), allowedRoles);
    }

    public SysUser requireApiRole(Long apiId, Set<String> allowedRoles) {
        DataApi api = dataApiMapper.selectById(apiId);
        if (api == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Data API not found: " + apiId);
        }
        return requireWorkspaceRole(api.getWorkspaceId(), allowedRoles);
    }

    public SysUser requireApiVersionRole(Long versionId, Set<String> allowedRoles) {
        ApiVersion ver = apiVersionMapper.selectById(versionId);
        if (ver == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found: " + versionId);
        }
        return requireApiRole(ver.getApiId(), allowedRoles);
    }

    public SysUser requireSubscriptionApprover(Long subscriptionId) {
        Subscription sub = subscriptionMapper.selectById(subscriptionId);
        if (sub == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + subscriptionId);
        }
        return requireApiRole(sub.getApiId(), ADMIN_ONLY);
    }

    /**
     * Resolves the real owning workspace of a governance target (ignoring any client-supplied workspaceId)
     * and enforces role permissions against that true owner.
     * Platform-wide targets (PHYSICAL_ENDPOINT, CONSUMER_APP) strictly require SUPER_ADMIN.
     */
    public AuthorizedGovernanceTarget authorizeGovernanceTarget(String targetType, Long targetId, Set<String> allowedRoles) {
        if (targetType == null || targetType.isBlank() || targetId == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "targetType and targetId are required");
        }
        String normalized = targetType.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "PHYSICAL_ENDPOINT" -> {
                if (physicalEndpointMapper.selectById(targetId) == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "PhysicalEndpoint not found: " + targetId);
                }
                SysUser admin = requireSuperAdminConsole();
                yield new AuthorizedGovernanceTarget(admin, 0L, normalized, targetId);
            }
            case "CONSUMER_APP" -> {
                if (consumerAppMapper.selectById(targetId) == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "ConsumerApp not found: " + targetId);
                }
                SysUser admin = requireSuperAdminConsole();
                yield new AuthorizedGovernanceTarget(admin, 0L, normalized, targetId);
            }
            case "DATASOURCE" -> {
                DatasourceEntity ds = datasourceMapper.selectById(targetId);
                if (ds == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found: " + targetId);
                }
                SysUser op = requireWorkspaceRole(ds.getWorkspaceId(), allowedRoles);
                yield new AuthorizedGovernanceTarget(op, ds.getWorkspaceId(), normalized, targetId);
            }
            case "DATA_API" -> {
                DataApi api = dataApiMapper.selectById(targetId);
                if (api == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "DataApi not found: " + targetId);
                }
                SysUser op = requireWorkspaceRole(api.getWorkspaceId(), allowedRoles);
                yield new AuthorizedGovernanceTarget(op, api.getWorkspaceId(), normalized, targetId);
            }
            case "SUBSCRIPTION" -> {
                Subscription sub = subscriptionMapper.selectById(targetId);
                if (sub == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Subscription not found: " + targetId);
                }
                DataApi api = dataApiMapper.selectById(sub.getApiId());
                if (api == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "DataApi not found: " + sub.getApiId());
                }
                SysUser op = requireWorkspaceRole(api.getWorkspaceId(), allowedRoles);
                yield new AuthorizedGovernanceTarget(op, api.getWorkspaceId(), normalized, targetId);
            }
            default -> throw new BusinessException(ErrorCode.PARAM_INVALID, "Unsupported governance targetType: " + targetType);
        };
    }

    /**
     * Resolves the authorized Workspace IDs for Console read/list queries.
     * Returns {@code null} ONLY when caller is SUPER_ADMIN and did not request a specific workspaceId (meaning unrestricted).
     */
    public Set<Long> resolveAuthorizedWorkspaceIds(SysUser user, Long requestedWorkspaceId) {
        if (isSuperAdmin(user)) {
            return requestedWorkspaceId != null ? Set.of(requestedWorkspaceId) : null;
        }
        Set<Long> memberWorkspaceIds = workspaceMemberMapper.selectList(
                        new LambdaQueryWrapper<WorkspaceMember>().eq(WorkspaceMember::getUserId, user.getId()))
                .stream()
                .map(WorkspaceMember::getWorkspaceId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (requestedWorkspaceId != null) {
            if (!memberWorkspaceIds.contains(requestedWorkspaceId)) {
                throw new BusinessException(ErrorCode.FORBIDDEN,
                        "User does not belong to workspaceId=" + requestedWorkspaceId);
            }
            return Set.of(requestedWorkspaceId);
        }
        return memberWorkspaceIds;
    }

    /**
     * Resolves authorized Workspace codes for AccessLog filtering.
     * Returns {@code null} ONLY for unrestricted SUPER_ADMIN.
     */
    public Set<String> resolveAuthorizedWorkspaceCodes(SysUser user, Long requestedWorkspaceId) {
        Set<Long> wsIds = resolveAuthorizedWorkspaceIds(user, requestedWorkspaceId);
        if (wsIds == null) {
            return null;
        }
        if (wsIds.isEmpty()) {
            return Set.of();
        }
        List<Workspace> workspaces = workspaceMapper.selectBatchIds((Collection<Long>) wsIds);
        return workspaces.stream()
                .map(Workspace::getCode)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Portal ownership guard: only the owner of the Consumer App (or SUPER_ADMIN) can manage its credentials/subscriptions.
     */
    public SysUser requirePortalAppOwner(Long appId) {
        SysUser user = requirePortalUser();
        ConsumerApp app = consumerAppMapper.selectById(appId);
        if (app == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Consumer App not found: " + appId);
        }
        if (!isSuperAdmin(user) && !user.getId().equals(app.getOwnerUserId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "Only the owner of Consumer App " + app.getAppCode() + " can perform this action");
        }
        return user;
    }

    public SysUser requirePortalCredentialOwner(Long credId) {
        AppCredential cred = appCredentialMapper.selectById(credId);
        if (cred == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "App Credential not found: " + credId);
        }
        return requirePortalAppOwner(cred.getAppId());
    }

    private SysUser loadActiveUser(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED, "User account is disabled or missing");
        }
        return user;
    }
}
