package com.dataapi.datasource.metadata;

import com.dataapi.common.auth.HmacAuthUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

/**
 * Discovers MySQL tables/columns (INFORMATION_SCHEMA) and Elasticsearch indices/mappings (ES 7.x & 8.x),
 * producing deterministic SHA-256 schema hashes for Schema Drift detection.
 */
public class MetadataCollector {

    private final ObjectMapper objectMapper;

    public MetadataCollector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnInfo {
        private String name;
        private String dataType;
        private boolean nullable;
        private String comment;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiscoveredDataset {
        private String datasetName;
        private String datasetType;
        private List<ColumnInfo> columns;
        private String schemaSnapshotJson;
        private String schemaHash;
    }

    public List<DiscoveredDataset> collectMySql(DataSource dataSource, String databaseName, Set<String> filterDatasets) {
        Map<String, String> tableTypes = new LinkedHashMap<>();
        Map<String, List<ColumnInfo>> columnsByTable = new LinkedHashMap<>();

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME")) {
                ps.setString(1, databaseName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tbl = rs.getString("TABLE_NAME");
                        if (filterDatasets != null && !filterDatasets.isEmpty()
                                && filterDatasets.stream().noneMatch(a -> a.equalsIgnoreCase(tbl))) {
                            continue;
                        }
                        String rawType = rs.getString("TABLE_TYPE");
                        tableTypes.put(tbl, rawType != null && rawType.contains("VIEW") ? "VIEW" : "TABLE");
                        columnsByTable.put(tbl, new ArrayList<>());
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_COMMENT " +
                            "FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION")) {
                ps.setString(1, databaseName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tbl = rs.getString("TABLE_NAME");
                        List<ColumnInfo> cols = columnsByTable.get(tbl);
                        if (cols == null) continue;
                        cols.add(ColumnInfo.builder()
                                .name(rs.getString("COLUMN_NAME"))
                                .dataType(rs.getString("DATA_TYPE"))
                                .nullable("YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")))
                                .comment(rs.getString("COLUMN_COMMENT"))
                                .build());
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to collect MySQL metadata for db=" + databaseName, e);
        }

        List<DiscoveredDataset> result = new ArrayList<>();
        for (Map.Entry<String, List<ColumnInfo>> entry : columnsByTable.entrySet()) {
            String json = toJson(entry.getValue());
            result.add(DiscoveredDataset.builder()
                    .datasetName(entry.getKey())
                    .datasetType(tableTypes.getOrDefault(entry.getKey(), "TABLE"))
                    .columns(entry.getValue())
                    .schemaSnapshotJson(json)
                    .schemaHash(HmacAuthUtil.sha256Hex(json.getBytes(StandardCharsets.UTF_8)))
                    .build());
        }
        return result;
    }

    public List<DiscoveredDataset> collectElasticsearch(RestClient restClient, Set<String> filterIndices) {
        List<DiscoveredDataset> result = new ArrayList<>();
        try {
            Request catReq = new Request("GET", "/_cat/indices");
            catReq.addParameter("format", "json");
            Response catResp = restClient.performRequest(catReq);
            JsonNode arr = objectMapper.readTree(EntityUtils.toString(catResp.getEntity(), StandardCharsets.UTF_8));
            for (JsonNode item : arr) {
                String indexName = item.path("index").asText("");
                if (indexName.isBlank() || indexName.startsWith(".")) continue;
                if (filterIndices != null && !filterIndices.isEmpty()
                        && filterIndices.stream().noneMatch(a -> a.equalsIgnoreCase(indexName))) {
                    continue;
                }
                Response mapResp = restClient.performRequest(new Request("GET", "/" + indexName + "/_mapping"));
                JsonNode mapRoot = objectMapper.readTree(EntityUtils.toString(mapResp.getEntity(), StandardCharsets.UTF_8));
                JsonNode props = mapRoot.path(indexName).path("mappings").path("properties");
                List<ColumnInfo> cols = new ArrayList<>();
                flattenEsProperties("", props, cols);
                cols.sort(Comparator.comparing(ColumnInfo::getName));
                String json = toJson(cols);
                result.add(DiscoveredDataset.builder()
                        .datasetName(indexName)
                        .datasetType("INDEX")
                        .columns(cols)
                        .schemaSnapshotJson(json)
                        .schemaHash(HmacAuthUtil.sha256Hex(json.getBytes(StandardCharsets.UTF_8)))
                        .build());
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to collect Elasticsearch metadata", e);
        }
        return result;
    }

    private void flattenEsProperties(String prefix, JsonNode propsNode, List<ColumnInfo> out) {
        if (propsNode == null || !propsNode.isObject()) return;
        propsNode.fields().forEachRemaining(entry -> {
            String fullName = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            JsonNode def = entry.getValue();
            if (def.has("properties")) {
                flattenEsProperties(fullName, def.get("properties"), out);
            } else {
                out.add(ColumnInfo.builder()
                        .name(fullName)
                        .dataType(def.path("type").asText("object"))
                        .nullable(true)
                        .build());
            }
        });
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
