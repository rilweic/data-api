package com.dataapi.controlplane.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.mapper.DatasourceMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaDriftScheduler {

    private final DatasourceMapper datasourceMapper;
    private final SchemaDriftService schemaDriftService;

    @Scheduled(fixedDelayString = "${data-api.drift.scan-interval-ms:300000}", initialDelay = 60000)
    public void scanEnabledDatasources() {
        List<DatasourceEntity> datasources = datasourceMapper.selectList(new LambdaQueryWrapper<DatasourceEntity>()
                .eq(DatasourceEntity::getStatus, "ENABLED"));
        for (DatasourceEntity datasource : datasources) {
            try {
                schemaDriftService.syncAndDetectDrift(datasource.getId());
            } catch (Exception e) {
                log.warn("Scheduled Schema Drift scan failed for datasourceId={}", datasource.getId(), e);
            }
        }
    }
}
