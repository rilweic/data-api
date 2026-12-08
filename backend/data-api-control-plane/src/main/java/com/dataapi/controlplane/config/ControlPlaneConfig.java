package com.dataapi.controlplane.config;

import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.masking.MaskingService;
import com.dataapi.common.validation.ParamSchemaValidator;
import com.dataapi.datasource.executor.ElasticsearchQueryExecutor;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.metadata.MetadataCollector;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
public class ControlPlaneConfig {

    @Bean
    public AesGcmCryptoService aesGcmCryptoService(
            @Value("${data-api.security.aes-master-key-base64}") String masterKeyBase64) {
        return new AesGcmCryptoService(masterKeyBase64);
    }

    @Bean
    public MaskingService maskingService() {
        return new MaskingService();
    }

    @Bean
    public ParamSchemaValidator paramSchemaValidator(ObjectMapper objectMapper) {
        return new ParamSchemaValidator(objectMapper);
    }

    @Bean
    public SqlSecurityAuditor sqlSecurityAuditor() {
        return new SqlSecurityAuditor();
    }

    @Bean(destroyMethod = "close")
    public DatasourcePoolManager datasourcePoolManager(AesGcmCryptoService cryptoService, ObjectMapper objectMapper) {
        return new DatasourcePoolManager(cryptoService, objectMapper);
    }

    @Bean
    public MySqlQueryExecutor mySqlQueryExecutor() {
        return new MySqlQueryExecutor();
    }

    @Bean
    public ElasticsearchQueryExecutor elasticsearchQueryExecutor(ObjectMapper objectMapper) {
        return new ElasticsearchQueryExecutor(objectMapper);
    }

    @Bean
    public MetadataCollector metadataCollector(ObjectMapper objectMapper) {
        return new MetadataCollector(objectMapper);
    }

    @Bean(destroyMethod = "close")
    public PhysicalConcurrencyLeaseManager physicalConcurrencyLeaseManager(StringRedisTemplate redisTemplate) {
        return new PhysicalConcurrencyLeaseManager(redisTemplate, 10_000L);
    }
}
