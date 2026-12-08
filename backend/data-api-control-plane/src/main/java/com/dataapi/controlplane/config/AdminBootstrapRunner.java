package com.dataapi.controlplane.config;

import cn.dev33.satoken.secure.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.domain.entity.SysUser;
import com.dataapi.domain.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Ensures the seeded 'admin' account accepts the documented default password 'admin123'
 * if still holding the initial V1 placeholder hash.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final String LEGACY_PLACEHOLDER_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final SysUserMapper sysUserMapper;

    @Override
    public void run(ApplicationArguments args) {
        SysUser admin = sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, "admin"));
        if (admin != null && LEGACY_PLACEHOLDER_HASH.equals(admin.getPasswordHash())) {
            admin.setPasswordHash(BCrypt.hashpw("admin123"));
            sysUserMapper.updateById(admin);
            log.info("Updated seeded admin password hash to BCrypt('admin123')");
        }
    }
}
