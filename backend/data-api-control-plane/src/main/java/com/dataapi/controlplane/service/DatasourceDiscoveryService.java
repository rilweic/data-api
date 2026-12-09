package com.dataapi.controlplane.service;

import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.datasource.metadata.MetadataCollector.DiscoveredDataset;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class DatasourceDiscoveryService {

    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,253}$");
    private static final Pattern DATABASE_PATTERN = Pattern.compile("^[A-Za-z0-9_$]{0,64}$");
    private static final int MAX_CONCURRENT_CONNECTIONS = 4;
    private static final int MAX_REQUESTS_PER_WINDOW = 20;
    private static final long REQUEST_WINDOW_MILLIS = 60_000L;

    private final DatasourceMapper datasourceMapper;
    private final AesGcmCryptoService cryptoService;
    private final ObjectMapper objectMapper;
    private final Semaphore connectionSlots = new Semaphore(MAX_CONCURRENT_CONNECTIONS);
    private final Map<Long, Deque<Long>> requestWindows = new ConcurrentHashMap<>();

    @Data
    @Builder
    public static class DiscoveryResult {
        private List<String> databases;
        private List<DiscoveredDataset> datasets;
    }

    /**
     * Discovers MySQL schemas/tables for the create form, or for an already saved Datasource.
     *
     * <p>When {@code datasourceId} is supplied the connection target and credentials always come from
     * the stored Datasource: the caller may only choose another schema on the same instance. This is
     * deliberate — otherwise a Workspace developer could redirect the stored password to an arbitrary
     * MySQL server by editing the form host.</p>
     */
    public DiscoveryResult discoverMySql(Long datasourceId, EndpointConfig requestedConfig,
                                         String requestedUsername, String requestedPassword, Long actorUserId) {
        checkRateLimit(actorUserId);
        DatasourceEntity existing = datasourceId != null ? datasourceMapper.selectById(datasourceId) : null;
        if (datasourceId != null && existing == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Datasource not found");
        }

        String host;
        int port;
        String database;
        String username;
        String password;
        if (existing != null) {
            if (!"MYSQL".equalsIgnoreCase(existing.getType())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "仅 MySQL Datasource 支持加载库表");
            }
            EndpointConfig stored = parseExistingConfig(existing);
            if (stored == null || isBlank(stored.getHost())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Datasource endpointConfig 缺少 Host");
            }
            int storedPort = stored.getPort() != null ? stored.getPort() : 3306;
            if (requestedConfig != null) {
                if (!isBlank(requestedConfig.getHost())
                        && !requestedConfig.getHost().trim().equalsIgnoreCase(stored.getHost().trim())) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "加载库表只能使用数据源已保存的 Host；修改 Host 请先保存数据源");
                }
                if (requestedConfig.getPort() != null && requestedConfig.getPort() != storedPort) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "加载库表只能使用数据源已保存的端口；修改端口请先保存数据源");
                }
                if (!isBlank(requestedConfig.getJdbcParams())) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "不支持自定义 JDBC 参数");
                }
            }
            host = stored.getHost().trim();
            port = storedPort;
            database = requestedConfig != null && requestedConfig.getDatabase() != null
                    ? requestedConfig.getDatabase().trim()
                    : stored.getDatabase() != null ? stored.getDatabase().trim() : "";
            username = existing.getUsername();
            password = null;
        } else {
            EndpointConfig config = requestedConfig;
            if (config == null || isBlank(config.getHost())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Host、只读账号和密码是加载 MySQL 元数据的必填项");
            }
            if (!isBlank(config.getJdbcParams())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "不支持自定义 JDBC 参数");
            }
            host = config.getHost().trim();
            port = config.getPort() != null ? config.getPort() : 3306;
            database = config.getDatabase() != null ? config.getDatabase().trim() : "";
            username = requestedUsername != null ? requestedUsername.trim() : null;
            password = requestedPassword;
        }

        validateHost(host);
        validatePort(port);
        validateDatabase(database);
        if (existing != null && existing.getSecretCiphertext() != null) {
            password = cryptoService.decrypt(existing.getSecretCiphertext());
        }
        if (isBlank(username) || password == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Host、只读账号和密码是加载 MySQL 元数据的必填项");
        }

        String jdbcUrl = String.format(
                "jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                        + "&useSSL=false&allowPublicKeyRetrieval=true&allowLoadLocalInfile=false"
                        + "&allowUrlInLocalInfile=false&autoDeserialize=false&connectTimeout=5000&socketTimeout=10000",
                host, port, database);
        acquireConnectionSlot();
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setReadOnly(true);
            DiscoveryResult result = DiscoveryResult.builder()
                    .databases(listDatabases(connection))
                    .datasets(database.isEmpty() ? List.of() : listDatasets(connection, database))
                    .build();
            log.info("MySQL metadata discovery succeeded actor={} datasourceId={} database={} databases={} datasets={}",
                    actorUserId, datasourceId, database, result.getDatabases().size(), result.getDatasets().size());
            return result;
        } catch (BusinessException e) {
            log.warn("MySQL metadata discovery rejected actor={} datasourceId={} code={}",
                    actorUserId, datasourceId, e.getErrorCode().getCode());
            throw e;
        } catch (Exception e) {
            if (e instanceof SQLException sql
                    && ("28000".equals(sql.getSQLState()) || sql.getErrorCode() == 1045)) {
                log.warn("MySQL metadata discovery authentication failed actor={} datasourceId={} code={}",
                        actorUserId, datasourceId, sql.getErrorCode());
                throw new BusinessException(ErrorCode.PARAM_INVALID, "MySQL 只读账号或密码错误", e);
            }
            log.warn("MySQL metadata discovery failed actor={} datasourceId={} database={} error={}",
                    actorUserId, datasourceId, database, e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.DATASOURCE_UNAVAILABLE,
                    "无法加载 MySQL 元数据，请检查连接、账号权限和库名", e);
        } finally {
            connectionSlots.release();
        }
    }

    private void checkRateLimit(Long actorUserId) {
        long now = System.currentTimeMillis();
        Long key = actorUserId != null ? actorUserId : 0L;
        Deque<Long> window = requestWindows.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() >= REQUEST_WINDOW_MILLIS) {
                window.pollFirst();
            }
            if (window.size() >= MAX_REQUESTS_PER_WINDOW) {
                throw new BusinessException(ErrorCode.RATE_LIMIT_EXCEEDED, "加载库表请求过于频繁，请稍后再试");
            }
            window.addLast(now);
        }
    }

    private void acquireConnectionSlot() {
        try {
            if (!connectionSlots.tryAcquire(3, TimeUnit.SECONDS)) {
                throw new BusinessException(ErrorCode.RATE_LIMIT_EXCEEDED, "当前加载库表请求过多，请稍后再试");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.RATE_LIMIT_EXCEEDED, "加载库表请求被中断，请稍后再试");
        }
    }

    private void validateHost(String host) {
        if (!HOST_PATTERN.matcher(host).matches()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Host 格式不合法");
        }
    }

    private void validatePort(int port) {
        if (port < 1 || port > 65535) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "端口必须在 1-65535 之间");
        }
    }

    private void validateDatabase(String database) {
        if (!DATABASE_PATTERN.matcher(database).matches()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "库名格式不合法");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private List<String> listDatabases(Connection connection) throws Exception {
        List<String> databases = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA
                WHERE SCHEMA_NAME NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys')
                ORDER BY SCHEMA_NAME
                """);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) databases.add(rs.getString("SCHEMA_NAME"));
        }
        return databases;
    }

    private List<DiscoveredDataset> listDatasets(Connection connection, String database) throws Exception {
        List<DiscoveredDataset> datasets = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME")) {
            statement.setString(1, database);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String tableType = rs.getString("TABLE_TYPE");
                    datasets.add(DiscoveredDataset.builder()
                            .datasetName(rs.getString("TABLE_NAME"))
                            .datasetType(tableType != null && tableType.contains("VIEW") ? "VIEW" : "TABLE")
                            .build());
                }
            }
        }
        return datasets;
    }

    private EndpointConfig parseExistingConfig(DatasourceEntity existing) {
        if (existing == null) return null;
        try {
            return objectMapper.readValue(existing.getEndpointConfig(), EndpointConfig.class);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid Datasource endpointConfig", e);
        }
    }
}
