package com.dataapi.controlplane.web;

import cn.dev33.satoken.secure.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.security.SessionScopes;
import com.dataapi.domain.entity.SysUser;
import com.dataapi.domain.entity.Workspace;
import com.dataapi.domain.entity.WorkspaceMember;
import com.dataapi.domain.mapper.SysUserMapper;
import com.dataapi.domain.mapper.WorkspaceMapper;
import com.dataapi.domain.mapper.WorkspaceMemberMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Isolated authentication endpoints for Console (/console-api/auth/*) and Portal (/portal-api/auth/*).
 */
@RestController
@RequiredArgsConstructor
public class ConsoleAuthController {

    private final SysUserMapper userMapper;
    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final AuthorizationService authz;

    @Data
    public static class LoginRequest {
        private String username;
        private String password;
    }

    @PostMapping("/console-api/auth/login")
    public ApiResponse<Map<String, Object>> consoleLogin(@RequestBody LoginRequest req) {
        SysUser user = verifyCredentials(req);
        // Require SUPER_ADMIN or membership in at least one Workspace to log into Console
        if (!authz.isSuperAdmin(user)) {
            long count = workspaceMemberMapper.selectCount(new LambdaQueryWrapper<WorkspaceMember>()
                    .eq(WorkspaceMember::getUserId, user.getId()));
            if (count == 0) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "User has no Console workspace membership");
            }
        }
        SessionScopes.CONSOLE.login(user.getId());
        return ApiResponse.ok(UUID.randomUUID().toString(), buildLoginPayload(SessionScopes.CONSOLE.getTokenValue(), user));
    }

    @PostMapping("/console-api/auth/logout")
    public ApiResponse<Void> consoleLogout() {
        if (SessionScopes.CONSOLE.isLogin()) {
            SessionScopes.CONSOLE.logout();
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    @GetMapping("/console-api/auth/me")
    public ApiResponse<Map<String, Object>> consoleMe() {
        SysUser user = authz.requireConsoleUser();
        List<Workspace> workspaces = authz.isSuperAdmin(user)
                ? workspaceMapper.selectList(new LambdaQueryWrapper<Workspace>().eq(Workspace::getStatus, "ACTIVE"))
                : listMemberWorkspaces(user.getId());
        return ApiResponse.ok(UUID.randomUUID().toString(), Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "displayName", user.getDisplayName(),
                "platformRole", user.getPlatformRole(),
                "workspaces", workspaces
        ));
    }

    @PostMapping("/portal-api/auth/login")
    public ApiResponse<Map<String, Object>> portalLogin(@RequestBody LoginRequest req) {
        SysUser user = verifyCredentials(req);
        SessionScopes.PORTAL.login(user.getId());
        return ApiResponse.ok(UUID.randomUUID().toString(), buildLoginPayload(SessionScopes.PORTAL.getTokenValue(), user));
    }

    @PostMapping("/portal-api/auth/logout")
    public ApiResponse<Void> portalLogout() {
        if (SessionScopes.PORTAL.isLogin()) {
            SessionScopes.PORTAL.logout();
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    @GetMapping("/portal-api/auth/me")
    public ApiResponse<Map<String, Object>> portalMe() {
        SysUser user = authz.requirePortalUser();
        return ApiResponse.ok(UUID.randomUUID().toString(), Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "displayName", user.getDisplayName(),
                "platformRole", user.getPlatformRole()
        ));
    }

    private SysUser verifyCredentials(LoginRequest req) {
        if (req.getUsername() == null || req.getPassword() == null) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED, "Username and password required");
        }
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, req.getUsername()));
        if (user == null || !"ACTIVE".equals(user.getStatus())
                || user.getPasswordHash() == null
                || !user.getPasswordHash().startsWith("$2")
                || !BCrypt.checkpw(req.getPassword(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED, "Invalid username or password");
        }
        return user;
    }

    private Map<String, Object> buildLoginPayload(String token, SysUser user) {
        return Map.of(
                "token", token,
                "user", Map.of(
                        "id", user.getId(),
                        "username", user.getUsername(),
                        "displayName", user.getDisplayName(),
                        "platformRole", user.getPlatformRole()
                )
        );
    }

    private List<Workspace> listMemberWorkspaces(Long userId) {
        List<Long> wsIds = workspaceMemberMapper.selectList(new LambdaQueryWrapper<WorkspaceMember>()
                        .eq(WorkspaceMember::getUserId, userId))
                .stream().map(WorkspaceMember::getWorkspaceId).toList();
        if (wsIds.isEmpty()) return List.of();
        return workspaceMapper.selectList(new LambdaQueryWrapper<Workspace>()
                .in(Workspace::getId, wsIds).eq(Workspace::getStatus, "ACTIVE"));
    }
}
