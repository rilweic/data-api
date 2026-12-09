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
        Map<String, Set<String>> filtersBySchema = new LinkedHashMap<>();
        if (filterDatasets == null || filterDatasets.isEmpty()) {
            if (databaseName == null || databaseName.isBlank()) {
                return List.of();
            }
            filtersBySchema.put(databaseName, null);
        } else {
            for (String grant : filterDatasets) {
                String normalizedGrant = grant == null ? "" : grant.trim();
                int separator = normalizedGrant.indexOf('.');
                String schema = separator > 0
                        ? unquote(normalizedGrant.substring(0, separator))
                        : unquote(databaseName);
                String table = unquote(separator > 0 ? normalizedGrant.substring(separator + 1) : normalizedGrant);
                if (schema == null || schema.isBlank() || table == null || table.isBlank()) continue;
                filtersBySchema.computeIfAbsent(schema, ignored -> new LinkedHashSet<>()).add(normalizedGrant);
            }
        }
        if (filtersBySchema.isEmpty()) {
            return List.of();
        }

        List<String> schemas = new ArrayList<>(filtersBySchema.keySet());
        try (Connection conn = dataSource.getConnection()) {
            return collectMySqlSchemas(conn, databaseName, schemas, filtersBySchema);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to collect MySQL metadata for db=" + databaseName, e);
        }
    }

    /**
     * Collects every requested schema with two INFORMATION_SCHEMA queries instead of two per schema.
     */
    private List<DiscoveredDataset> collectMySqlSchemas(Connection conn, String defaultDatabase,
                                                        List<String> schemas,
                                                        Map<String, Set<String>> filtersBySchema) throws Exception {
        String placeholders = String.join(", ", Collections.nCopies(schemas.size(), "?"));
        Map<String, String> tableTypes = new LinkedHashMap<>();
        Map<String, List<ColumnInfo>> columnsByTable = new LinkedHashMap<>();
        List<String[]> tables = new ArrayList<>();

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES "
                        + "WHERE TABLE_SCHEMA IN (" + placeholders + ") ORDER BY TABLE_SCHEMA, TABLE_NAME")) {
            bindSchemas(ps, schemas);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String schema = rs.getString("TABLE_SCHEMA");
                    String table = rs.getString("TABLE_NAME");
                    Set<String> filters = filtersFor(filtersBySchema, schema);
                    if (filters != null && !filters.isEmpty()
                            && filters.stream().noneMatch(grant -> matchesDatasetFilter(grant, table))) {
                        continue;
                    }
                    String key = tableKey(schema, table);
                    String rawType = rs.getString("TABLE_TYPE");
                    tableTypes.put(key, rawType != null && rawType.contains("VIEW") ? "VIEW" : "TABLE");
                    columnsByTable.put(key, new ArrayList<>());
                    tables.add(new String[]{schema, table});
                }
            }
        }
        if (tables.isEmpty()) {
            return List.of();
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_COMMENT "
                        + "FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA IN (" + placeholders + ") "
                        + "ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION")) {
            bindSchemas(ps, schemas);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<ColumnInfo> cols = columnsByTable.get(
                            tableKey(rs.getString("TABLE_SCHEMA"), rs.getString("TABLE_NAME")));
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

        List<DiscoveredDataset> result = new ArrayList<>(tables.size());
        for (String[] table : tables) {
            String schema = table[0];
            String tableName = table[1];
            String key = tableKey(schema, tableName);
            List<ColumnInfo> columns = columnsByTable.get(key);
            String json = toJson(columns);
            result.add(DiscoveredDataset.builder()
                    .datasetName(datasetName(schema, tableName, defaultDatabase,
                            filtersFor(filtersBySchema, schema)))
                    .datasetType(tableTypes.getOrDefault(key, "TABLE"))
                    .columns(columns)
                    .schemaSnapshotJson(json)
                    .schemaHash(HmacAuthUtil.sha256Hex(json.getBytes(StandardCharsets.UTF_8)))
                    .build());
        }
        return result;
    }

    private static void bindSchemas(PreparedStatement ps, List<String> schemas) throws Exception {
        for (int i = 0; i < schemas.size(); i++) {
            ps.setString(i + 1, schemas.get(i));
        }
    }

    private static String tableKey(String schema, String table) {
        return schema.length() + ":" + schema + ":" + table;
    }

    private static Set<String> filtersFor(Map<String, Set<String>> filtersBySchema, String schema) {
        Set<String> filters = filtersBySchema.get(schema);
        if (filters != null) return filters;
        for (Map.Entry<String, Set<String>> entry : filtersBySchema.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(schema)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String datasetName(String schema, String table, String defaultDatabase, Set<String> filters) {
        boolean defaultSchema = schema != null && defaultDatabase != null && schema.equalsIgnoreCase(defaultDatabase);
        boolean unqualified = defaultSchema && (filters == null || filters.isEmpty()
                || filters.stream().anyMatch(item -> {
                    String candidate = item == null ? "" : item.trim();
                    return !candidate.contains(".") && unquote(candidate).equalsIgnoreCase(table);
                }));
        return unqualified ? table : schema + "." + table;
    }

    private boolean matchesDatasetFilter(String grant, String table) {
        int separator = grant.indexOf('.');
        String dataset = separator > 0 ? grant.substring(separator + 1) : grant;
        return unquote(dataset).equalsIgnoreCase(table);
    }

    private static String unquote(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            if ((first == '`' && last == '`') || (first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return trimmed.substring(1, trimmed.length() - 1).trim();
            }
        }
        return trimmed;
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
