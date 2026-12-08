package com.dataapi.controlplane.web;

import cn.dev33.satoken.secure.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.sync.TransactionalSyncPublisher;
import com.dataapi.domain.entity.SysUser;
import com.dataapi.domain.entity.Workspace;
import com.dataapi.domain.entity.WorkspaceMember;
import com.dataapi.domain.mapper.SysUserMapper;
import com.dataapi.domain.mapper.WorkspaceMapper;
import com.dataapi.domain.mapper.WorkspaceMemberMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/console-api/v1")
@RequiredArgsConstructor
public class WorkspaceAdminController {

    private static final Set<String> ROLES = Set.of("WORKSPACE_ADMIN", "API_DEVELOPER", "VIEWER");

    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceMemberMapper memberMapper;
    private final SysUserMapper userMapper;
    private final AuthorizationService authz;
    private final TransactionalSyncPublisher syncPublisher;

    @Data
    public static class WorkspaceReq {
        private String code;
        private String name;
        private String description;
        private String status;
    }

    @Data
    public static class UserReq {
        private String username;
        private String password;
        private String displayName;
        private String email;
    }

    @Data
    public static class MemberReq {
        private String username;
        private String role;
    }

    @GetMapping("/workspaces")
    public ApiResponse<List<Workspace>> listWorkspaces() {
        SysUser user = authz.requireConsoleUser();
        if (authz.isSuperAdmin(user)) {
            return ApiResponse.ok(UUID.randomUUID().toString(), workspaceMapper.selectList(
                    new LambdaQueryWrapper<Workspace>().orderByAsc(Workspace::getId)));
        }
        List<Long> ids = memberMapper.selectList(new LambdaQueryWrapper<WorkspaceMember>()
                        .eq(WorkspaceMember::getUserId, user.getId()))
                .stream().map(WorkspaceMember::getWorkspaceId).toList();
        List<Workspace> workspaces = ids.isEmpty() ? List.of() : workspaceMapper.selectList(
                new LambdaQueryWrapper<Workspace>().in(Workspace::getId, ids).orderByAsc(Workspace::getId));
        return ApiResponse.ok(UUID.randomUUID().toString(), workspaces);
    }

    @PostMapping("/workspaces")
    @Transactional(rollbackFor = Exception.class)
    public ApiResponse<Workspace> createWorkspace(@RequestBody WorkspaceReq req) {
        SysUser operator = authz.requireSuperAdminConsole();
        requireText(req.getCode(), "Workspace code");
        requireText(req.getName(), "Workspace name");
        Workspace workspace = new Workspace();
        workspace.setCode(req.getCode().trim());
        workspace.setName(req.getName().trim());
        workspace.setDescription(req.getDescription());
        workspace.setStatus("ACTIVE");
        workspace.setCreatedBy(operator.getId());
        workspaceMapper.insert(workspace);
        syncPublisher.recordAndSchedulePublish("WORKSPACE", workspace.getId(), "UPSERT");
        return ApiResponse.ok(UUID.randomUUID().toString(), workspace);
    }

    @PutMapping("/workspaces/{workspaceId}")
    @Transactional(rollbackFor = Exception.class)
    public ApiResponse<Workspace> updateWorkspace(@PathVariable Long workspaceId,
                                                  @RequestBody WorkspaceReq req) {
        authz.requireSuperAdminConsole();
        Workspace workspace = requireWorkspace(workspaceId);
        if (req.getName() != null && !req.getName().isBlank()) workspace.setName(req.getName().trim());
        if (req.getDescription() != null) workspace.setDescription(req.getDescription());
        if (req.getStatus() != null) {
            if (!Set.of("ACTIVE", "DISABLED").contains(req.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Workspace status must be ACTIVE or DISABLED");
            }
            workspace.setStatus(req.getStatus());
        }
        workspaceMapper.updateById(workspace);
        syncPublisher.recordAndSchedulePublish("WORKSPACE", workspace.getId(), "UPSERT");
        return ApiResponse.ok(UUID.randomUUID().toString(), workspace);
    }

    @GetMapping("/users")
    public ApiResponse<List<SysUser>> listUsers() {
        authz.requireSuperAdminConsole();
        List<SysUser> users = userMapper.selectList(new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getId));
        users.forEach(user -> user.setPasswordHash(null));
        return ApiResponse.ok(UUID.randomUUID().toString(), users);
    }

    @PostMapping("/users")
    public ApiResponse<SysUser> createUser(@RequestBody UserReq req) {
        SysUser operator = authz.requireSuperAdminConsole();
        requireText(req.getUsername(), "Username");
        if (req.getPassword() == null || req.getPassword().length() < 8) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Password must contain at least 8 characters");
        }
        SysUser user = new SysUser();
        user.setUsername(req.getUsername().trim());
        user.setPasswordHash(BCrypt.hashpw(req.getPassword()));
        user.setDisplayName(req.getDisplayName() == null || req.getDisplayName().isBlank()
                ? req.getUsername().trim() : req.getDisplayName().trim());
        user.setEmail(req.getEmail());
        user.setPlatformRole("USER");
        user.setStatus("ACTIVE");
        user.setCreatedBy(operator.getId());
        userMapper.insert(user);
        user.setPasswordHash(null);
        return ApiResponse.ok(UUID.randomUUID().toString(), user);
    }

    @GetMapping("/workspaces/{workspaceId}/members")
    public ApiResponse<List<Map<String, Object>>> listMembers(@PathVariable Long workspaceId) {
        authz.requireWorkspaceRole(workspaceId, AuthorizationService.ANY_MEMBER);
        List<WorkspaceMember> members = memberMapper.selectList(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getWorkspaceId, workspaceId).orderByAsc(WorkspaceMember::getId));
        List<Map<String, Object>> result = new ArrayList<>();
        for (WorkspaceMember member : members) {
            SysUser user = userMapper.selectById(member.getUserId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", member.getId());
            row.put("workspaceId", workspaceId);
            row.put("userId", member.getUserId());
            row.put("username", user != null ? user.getUsername() : "unknown");
            row.put("displayName", user != null ? user.getDisplayName() : "unknown");
            row.put("role", member.getRole());
            result.add(row);
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), result);
    }

    @PostMapping("/workspaces/{workspaceId}/members")
    public ApiResponse<WorkspaceMember> addMember(@PathVariable Long workspaceId,
                                                  @RequestBody MemberReq req) {
        SysUser operator = authz.requireWorkspaceRole(workspaceId, AuthorizationService.ADMIN_ONLY);
        requireWorkspace(workspaceId);
        requireText(req.getUsername(), "Username");
        String role = normalizeRole(req.getRole());
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, req.getUsername().trim()));
        if (user == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "User not found");
        WorkspaceMember member = memberMapper.selectIncludingDeleted(workspaceId, user.getId());
        if (member == null) {
            member = new WorkspaceMember();
            member.setWorkspaceId(workspaceId);
            member.setUserId(user.getId());
            member.setCreatedBy(operator.getId());
            member.setRole(role);
            memberMapper.insert(member);
        } else if (Integer.valueOf(1).equals(member.getDeleted())) {
            memberMapper.restore(member.getId(), role);
            member.setDeleted(0);
            member.setRole(role);
        } else {
            member.setRole(role);
            memberMapper.updateById(member);
        }
        return ApiResponse.ok(UUID.randomUUID().toString(), member);
    }

    @DeleteMapping("/workspaces/{workspaceId}/members/{userId}")
    public ApiResponse<Void> removeMember(@PathVariable Long workspaceId, @PathVariable Long userId) {
        SysUser operator = authz.requireWorkspaceRole(workspaceId, AuthorizationService.ADMIN_ONLY);
        if (operator.getId().equals(userId)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "You cannot remove your own Workspace membership");
        }
        memberMapper.delete(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getWorkspaceId, workspaceId).eq(WorkspaceMember::getUserId, userId));
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    private Workspace requireWorkspace(Long workspaceId) {
        Workspace workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Workspace not found");
        return workspace;
    }

    private String normalizeRole(String role) {
        String normalized = role == null ? "VIEWER" : role.toUpperCase(Locale.ROOT);
        if (!ROLES.contains(normalized)) throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid Workspace role");
        return normalized;
    }

    private void requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new BusinessException(ErrorCode.PARAM_INVALID, field + " is required");
    }
}
