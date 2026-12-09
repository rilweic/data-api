package com.dataapi.controlplane.service;

import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.error.BusinessException;
import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;
import com.dataapi.domain.entity.DatasourceEntity;
import com.dataapi.domain.mapper.DatasourceMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DatasourceDiscoveryServiceTest {

    private final DatasourceMapper datasourceMapper = mock(DatasourceMapper.class);
    private final AesGcmCryptoService cryptoService = mock(AesGcmCryptoService.class);
    private DatasourceDiscoveryService service;

    @BeforeEach
    void setUp() {
        service = new DatasourceDiscoveryService(datasourceMapper, cryptoService, new ObjectMapper());
        DatasourceEntity datasource = new DatasourceEntity();
        datasource.setId(10L);
        datasource.setType("MYSQL");
        datasource.setUsername("reader");
        datasource.setSecretCiphertext("cipher");
        datasource.setEndpointConfig("{\"host\":\"db.internal\",\"port\":3306,\"database\":\"platform\"}");
        when(datasourceMapper.selectById(10L)).thenReturn(datasource);
    }

    @Test
    void rejectsHostOverrideForSavedDatasource() {
        assertThatThrownBy(() -> service.discoverMySql(10L, config("evil.example.com", 3306, "aux"), null, null, 99L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Host");
        verifyNoInteractions(cryptoService);
    }

    @Test
    void rejectsPortOverrideForSavedDatasource() {
        assertThatThrownBy(() -> service.discoverMySql(10L, config("db.internal", 3307, "aux"), null, null, 99L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("端口");
        verifyNoInteractions(cryptoService);
    }

    @Test
    void rejectsClientSuppliedJdbcParams() {
        EndpointConfig config = config("db.internal", 3306, "aux");
        config.setJdbcParams("allowLoadLocalInfile=true");
        assertThatThrownBy(() -> service.discoverMySql(10L, config, null, null, 99L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("JDBC");
        verifyNoInteractions(cryptoService);
    }

    @Test
    void rejectsUnsafeDatabaseNameBeforeUsingStoredPassword() {
        assertThatThrownBy(() -> service.discoverMySql(
                10L, config("db.internal", 3306, "aux?allowLoadLocalInfile=true"), null, null, 99L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("库名");
        verifyNoInteractions(cryptoService);
    }

    @Test
    void rejectsNonMysqlDatasource() {
        DatasourceEntity elasticsearch = new DatasourceEntity();
        elasticsearch.setId(11L);
        elasticsearch.setType("ELASTICSEARCH");
        elasticsearch.setEndpointConfig("{\"nodes\":[\"http://localhost:9200\"]}");
        when(datasourceMapper.selectById(11L)).thenReturn(elasticsearch);

        assertThatThrownBy(() -> service.discoverMySql(11L, null, null, null, 99L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("MySQL");
    }

    private static EndpointConfig config(String host, Integer port, String database) {
        EndpointConfig config = new EndpointConfig();
        config.setHost(host);
        config.setPort(port);
        config.setDatabase(database);
        return config;
    }
}
