package com.dataapi.controlplane.config;

import cn.dev33.satoken.secure.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.domain.entity.SysUser;
import com.dataapi.domain.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Explicit admin initialization and upgrade-hardening flow (no hardcoded default password!).
 * - Administrators initialize or rotate the 'admin' password via DATA_API_INIT_ADMIN_PASSWORD (>= 8 chars, never "admin123").
 * - On fresh install OR upgrade from legacy versions that seeded "admin123" (even with random BCrypt salt),
 *   if no valid DATA_API_INIT_ADMIN_PASSWORD is provided, the 'admin' account is immediately LOCKED.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final String LEGACY_PLACEHOLDER_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";
    private static final String LEGACY_PUBLIC_DEFAULT_PASSWORD = "admin123";
    public static final String LOCKED_PASSWORD_SENTINEL = "!LOCKED_RUN_INIT_ADMIN_PASSWORD!";

    private final SysUserMapper sysUserMapper;

    @Value("${data-api.security.init-admin-password:}")
    private String initAdminPassword;

    @Override
    public void run(ApplicationArguments args) {
        reconcileAdminAccount(initAdminPassword);
    }

    /**
     * Package/public entry point for deterministic testing and startup execution.
     */
    public void reconcileAdminAccount(String configuredInitPassword) {
        SysUser admin = sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, "admin"));
        if (admin == null) {
            return;
        }
        if (configuredInitPassword != null && !configuredInitPassword.isBlank()) {
            if (configuredInitPassword.length() < 8) {
                throw new IllegalStateException("DATA_API_INIT_ADMIN_PASSWORD must be at least 8 characters");
            }
            if (LEGACY_PUBLIC_DEFAULT_PASSWORD.equals(configuredInitPassword)) {
                throw new IllegalStateException("DATA_API_INIT_ADMIN_PASSWORD must not be the legacy public default password");
            }
            admin.setPasswordHash(BCrypt.hashpw(configuredInitPassword));
            admin.setStatus("ACTIVE");
            sysUserMapper.updateById(admin);
            log.info("Initialized/rotated 'admin' password from DATA_API_INIT_ADMIN_PASSWORD and ensured ACTIVE status");
            return;
        }

        if (usesLegacyDefaultOrPlaceholder(admin.getPasswordHash())) {
            admin.setPasswordHash(LOCKED_PASSWORD_SENTINEL);
            admin.setStatus("LOCKED");
            sysUserMapper.updateById(admin);
            log.error("SECURITY LOCK: 'admin' account used legacy placeholder or known default password ('admin123') and has been LOCKED. "
                    + "Restart once with DATA_API_INIT_ADMIN_PASSWORD (>= 8 chars, not 'admin123') to rotate and unlock.");
        }
    }

    private boolean usesLegacyDefaultOrPlaceholder(String storedHash) {
        if (storedHash == null || storedHash.isBlank()) {
            return true;
        }
        if (LEGACY_PLACEHOLDER_HASH.equals(storedHash)) {
            return true;
        }
        if (storedHash.startsWith("$2a$") || storedHash.startsWith("$2b$") || storedHash.startsWith("$2y$")) {
            try {
                return BCrypt.checkpw(LEGACY_PUBLIC_DEFAULT_PASSWORD, storedHash);
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }
}
