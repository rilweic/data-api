package com.dataapi.dataplane.config;

import com.dataapi.common.auth.JwtCredentialTokenService;
import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.masking.MaskingService;
import com.dataapi.common.validation.ParamSchemaValidator;
import com.dataapi.dataplane.sync.ContiguousWatermarkSyncManager;
import com.dataapi.datasource.executor.ElasticsearchQueryExecutor;
import com.dataapi.datasource.executor.MySqlQueryExecutor;
import com.dataapi.datasource.pool.DatasourcePoolManager;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.governance.cache.L2ResponseCacheService;
import com.dataapi.governance.concurrency.PhysicalConcurrencyLeaseManager;
import com.dataapi.governance.quota.SameSlotQuotaService;
import com.dataapi.governance.ratelimit.DistributedRateLimitService;
import com.dataapi.governance.resilience.OrthogonalResilienceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class DataPlaneConfig {

    @Bean
    public AesGcmCryptoService aesGcmCryptoService(
            @Value("${data-api.security.aes-master-key-base64}") String masterKeyBase64) {
        return new AesGcmCryptoService(masterKeyBase64);
    }

    @Bean
    public JwtCredentialTokenService jwtCredentialTokenService(
            @Value("${data-api.security.jwt-secret}") String jwtSecret) {
        return new JwtCredentialTokenService(jwtSecret, 1800L);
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
    public DistributedRateLimitService distributedRateLimitService(StringRedisTemplate redisTemplate) {
        return new DistributedRateLimitService(redisTemplate);
    }

    @Bean
    public SameSlotQuotaService sameSlotQuotaService(StringRedisTemplate redisTemplate) {
        return new SameSlotQuotaService(redisTemplate);
    }

    @Bean
    public L2ResponseCacheService l2ResponseCacheService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        return new L2ResponseCacheService(redisTemplate, objectMapper);
    }

    @Bean
    public OrthogonalResilienceManager orthogonalResilienceManager() {
        return new OrthogonalResilienceManager();
    }

    @Bean(destroyMethod = "close")
    public PhysicalConcurrencyLeaseManager physicalConcurrencyLeaseManager(
            StringRedisTemplate redisTemplate,
            @Value("${data-api.concurrency.default-lease-ttl-ms:15000}") long defaultLeaseTtlMs) {
        return new PhysicalConcurrencyLeaseManager(redisTemplate, defaultLeaseTtlMs);
    }

    @Bean
    public RedisMessageListenerContainer syncListenerContainer(
            RedisConnectionFactory connectionFactory,
            ContiguousWatermarkSyncManager syncManager,
            @Value("${data-api.sync.redis-channel:dataapi:sync:events}") String channel) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (message, pattern) -> syncManager.onPubSubMessage(new String(message.getBody())),
                new ChannelTopic(channel));
        return container;
    }
}
