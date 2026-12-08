package com.dataapi.datasource.pool;

import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.datasource.model.DatasourceModels.BudgetConfig;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.DatasourceEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;

import java.io.Closeable;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Manages isolated per-Datasource HikariCP and Elasticsearch low-level RestClient pools (ADR-0006, ADR-0007).
 * Uses pre-warm -> atomic swap -> delayed graceful drain close on configuration changes.
 */
@Slf4j
public class DatasourcePoolManager implements Closeable {

    private static final long DRAIN_DELAY_SECONDS = 10L;

    private final AesGcmCryptoService cryptoService;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<Long, PoolEntry<HikariDataSource>> mysqlPools = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, PoolEntry<RestClient>> esClients = new ConcurrentHashMap<>();
    private final ScheduledExecutorService drainScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "datasource-pool-drain");
        t.setDaemon(true);
        return t;
    });

    private record PoolEntry<T>(T client, String configSignature) {
    }

    public DatasourcePoolManager(AesGcmCryptoService cryptoService, ObjectMapper objectMapper) {
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
    }

    public HikariDataSource getOrCreateMySqlPool(DatasourceEntity ds, int effectiveLocalPoolSize) {
        String sig = buildSignature(ds, effectiveLocalPoolSize);
        PoolEntry<HikariDataSource> existing = mysqlPools.get(ds.getId());
        if (existing != null && existing.configSignature().equals(sig) && !existing.client().isClosed()) {
            return existing.client();
        }
        HikariDataSource newPool = createMySqlPool(ds, effectiveLocalPoolSize);
        PoolEntry<HikariDataSource> previous = mysqlPools.put(ds.getId(), new PoolEntry<>(newPool, sig));
        if (previous != null && previous.client() != null) {
            scheduleClose(previous.client(), "MySQL datasource " + ds.getId());
        }
        return newPool;
    }

    public RestClient getOrCreateEsClient(DatasourceEntity ds) {
        String sig = buildSignature(ds, 0);
        PoolEntry<RestClient> existing = esClients.get(ds.getId());
        if (existing != null && existing.configSignature().equals(sig)) {
            return existing.client();
        }
        RestClient newClient = createEsClient(ds);
        PoolEntry<RestClient> previous = esClients.put(ds.getId(), new PoolEntry<>(newClient, sig));
        if (previous != null && previous.client() != null) {
            scheduleClose(previous.client(), "ES datasource " + ds.getId());
        }
        return newClient;
    }

    public void evict(Long datasourceId) {
        PoolEntry<HikariDataSource> oldMysql = mysqlPools.remove(datasourceId);
        if (oldMysql != null) {
            scheduleClose(oldMysql.client(), "evicted MySQL datasource " + datasourceId);
        }
        PoolEntry<RestClient> oldEs = esClients.remove(datasourceId);
        if (oldEs != null) {
            scheduleClose(oldEs.client(), "evicted ES datasource " + datasourceId);
        }
    }

    /**
     * Opens a short-lived independent MySQL control connection (NOT drawn from the business query HikariCP pool)
     * for KILL QUERY and information_schema.PROCESSLIST confirmation when the query pool is saturated.
     */
    public Connection openMySqlControlConnection(DatasourceEntity ds) throws SQLException {
        EndpointConfig ep = parseJson(ds.getEndpointConfig(), EndpointConfig.class);
        String password = ds.getSecretCiphertext() != null ? cryptoService.decrypt(ds.getSecretCiphertext()) : "";
        int port = ep.getPort() != null ? ep.getPort() : 3306;
        String baseParams = (ep.getJdbcParams() != null && !ep.getJdbcParams().isBlank())
                ? ep.getJdbcParams()
                : "useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";
        String controlUrl = String.format("jdbc:mysql://%s:%d/%s?%s&connectTimeout=1500&socketTimeout=1500",
                ep.getHost(), port, ep.getDatabase(), baseParams);
        return DriverManager.getConnection(controlUrl, ds.getUsername(), password);
    }

    private HikariDataSource createMySqlPool(DatasourceEntity ds, int effectiveLocalPoolSize) {
        EndpointConfig ep = parseJson(ds.getEndpointConfig(), EndpointConfig.class);
        BudgetConfig budget = parseJson(ds.getBudgetConfig(), BudgetConfig.class);
        String password = ds.getSecretCiphertext() != null ? cryptoService.decrypt(ds.getSecretCiphertext()) : "";

        int port = ep.getPort() != null ? ep.getPort() : 3306;
        String extraParams = (ep.getJdbcParams() != null && !ep.getJdbcParams().isBlank())
                ? ep.getJdbcParams()
                : "useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";
        String jdbcUrl = String.format("jdbc:mysql://%s:%d/%s?%s", ep.getHost(), port, ep.getDatabase(), extraParams);

        HikariConfig config = new HikariConfig();
        config.setPoolName("ds-mysql-" + ds.getId());
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(ds.getUsername());
        config.setPassword(password);
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setReadOnly(true);
        config.setMaximumPoolSize(Math.max(1, effectiveLocalPoolSize));
        config.setMinimumIdle(0);
        config.setIdleTimeout(30_000L);
        config.setConnectionTimeout(budget.getConnectTimeoutMs() != null ? budget.getConnectTimeoutMs() : 5000L);
        config.setConnectionTestQuery("SELECT 1");
        return new HikariDataSource(config);
    }

    private RestClient createEsClient(DatasourceEntity ds) {
        EndpointConfig ep = parseJson(ds.getEndpointConfig(), EndpointConfig.class);
        BudgetConfig budget = parseJson(ds.getBudgetConfig(), BudgetConfig.class);
        List<String> nodes = ep.getNodes();
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException("ES datasource nodes must not be empty");
        }
        String defaultScheme = ep.getScheme() != null ? ep.getScheme() : "http";
        HttpHost[] hosts = nodes.stream().map(node -> {
            String normalized = node.contains("://") ? node : defaultScheme + "://" + node;
            URI uri = URI.create(normalized);
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
            return new HttpHost(uri.getHost(), port, uri.getScheme());
        }).toArray(HttpHost[]::new);

        int connectTimeout = budget.getConnectTimeoutMs() != null ? budget.getConnectTimeoutMs() : 5000;
        int socketTimeout = budget.getQueryTimeoutMs() != null ? budget.getQueryTimeoutMs() + 5000 : 15000;

        RestClientBuilder builder = RestClient.builder(hosts)
                .setRequestConfigCallback(rc -> rc.setConnectTimeout(connectTimeout).setSocketTimeout(socketTimeout));

        if (ds.getUsername() != null && !ds.getUsername().isBlank()) {
            String password = ds.getSecretCiphertext() != null ? cryptoService.decrypt(ds.getSecretCiphertext()) : "";
            BasicCredentialsProvider provider = new BasicCredentialsProvider();
            provider.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(ds.getUsername(), password));
            builder.setHttpClientConfigCallback(hc -> hc.setDefaultCredentialsProvider(provider));
        }
        return builder.build();
    }

    private String buildSignature(DatasourceEntity ds, int poolSize) {
        return ds.getEndpointConfig() + "|" + ds.getUsername() + "|" + ds.getSecretCiphertext()
                + "|" + ds.getBudgetConfig() + "|" + poolSize;
    }

    private <T> T parseJson(String json, Class<T> clazz) {
        try {
            return objectMapper.readValue(json, clazz);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSON config for " + clazz.getSimpleName(), e);
        }
    }

    private void scheduleClose(Closeable resource, String label) {
        drainScheduler.schedule(() -> {
            try {
                resource.close();
                log.info("Closed drained pool for {}", label);
            } catch (Exception e) {
                log.warn("Error closing drained pool for {}", label, e);
            }
        }, DRAIN_DELAY_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        drainScheduler.shutdownNow();
        for (Map.Entry<Long, PoolEntry<HikariDataSource>> e : mysqlPools.entrySet()) {
            try {
                e.getValue().client().close();
            } catch (Exception ignored) {
            }
        }
        for (Map.Entry<Long, PoolEntry<RestClient>> e : esClients.entrySet()) {
            try {
                e.getValue().client().close();
            } catch (Exception ignored) {
            }
        }
        mysqlPools.clear();
        esClients.clear();
    }
}
