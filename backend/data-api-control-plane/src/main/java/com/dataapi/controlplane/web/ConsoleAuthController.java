package com.dataapi.controlplane.web;

import cn.dev33.satoken.secure.BCrypt;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.ApiResponse;
import com.dataapi.domain.entity.SysUser;
import com.dataapi.domain.entity.Workspace;
import com.dataapi.domain.mapper.SysUserMapper;
import com.dataapi.domain.mapper.WorkspaceMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/console-api", "/portal-api"})
@RequiredArgsConstructor
public class ConsoleAuthController {

    private final SysUserMapper userMapper;
    private final WorkspaceMapper workspaceMapper;

    @Data
    public static class LoginRequest {
        private String username;
        private String password;
    }

    @PostMapping("/auth/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody LoginRequest req) {
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, req.getUsername()));
        if (user == null || !"ACTIVE".equals(user.getStatus())
                || !BCrypt.checkpw(req.getPassword(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED, "Invalid username or password");
        }
        StpUtil.login(user.getId());
        return ApiResponse.ok(UUID.randomUUID().toString(), Map.of(
                "token", StpUtil.getTokenValue(),
                "user", Map.of(
                        "id", user.getId(),
                        "username", user.getUsername(),
                        "displayName", user.getDisplayName(),
                        "platformRole", user.getPlatformRole()
                )
        ));
    }

    @PostMapping("/auth/logout")
    public ApiResponse<Void> logout() {
        StpUtil.logout();
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    @GetMapping("/auth/me")
    public ApiResponse<Map<String, Object>> me() {
        long userId = StpUtil.getLoginIdAsLong();
        SysUser user = userMapper.selectById(userId);
        List<Workspace> workspaces = workspaceMapper.selectList(
                new LambdaQueryWrapper<Workspace>().eq(Workspace::getStatus, "ACTIVE"));
        return ApiResponse.ok(UUID.randomUUID().toString(), Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "displayName", user.getDisplayName(),
                "platformRole", user.getPlatformRole(),
                "workspaces", workspaces
        ));
    }
}
