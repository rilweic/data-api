package com.dataapi.datasource.model;

import com.dataapi.common.model.PageMeta;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

public final class DatasourceModels {

    private DatasourceModels() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EndpointConfig {
        // MySQL fields
        private String host;
        private Integer port;
        private String database;
        private String jdbcParams;
        // ES fields
        private List<String> nodes;
        private String scheme;
        private String esVersion;
        private String clusterUuid;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BudgetConfig {
        @Builder.Default
        private Integer clusterMaxConcurrent = 20;
        @Builder.Default
        private Integer connectTimeoutMs = 5000;
        @Builder.Default
        private Integer queryTimeoutMs = 10000;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GuardrailConfig {
        @Builder.Default
        private Integer maxPageSize = 1000;
        @Builder.Default
        private Integer maxOffset = 10000;
        @Builder.Default
        private Boolean enableCursor = false;
        @Builder.Default
        private Integer queryTimeoutMs = 10000;
        @Builder.Default
        private Boolean strictReplayCheck = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CacheConfig {
        @Builder.Default
        private Boolean enabled = false;
        @Builder.Default
        private Boolean l1Enabled = false;
        @Builder.Default
        private Integer l1TtlSeconds = 15;
        @Builder.Default
        private Integer l2TtlSeconds = 60;
        @Builder.Default
        private Integer staleTtlSeconds = 300;
        @Builder.Default
        private Boolean cacheHitCountsQuota = true;
        @Builder.Default
        private Boolean staleCacheCountsQuota = false;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WizardFilter {
        private String column;
        /** EQ, NE, GT, GTE, LT, LTE, IN, LIKE, MATCH, RANGE */
        private String operator;
        private String paramName;
        private Boolean required;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WizardConfig {
        private String datasetName;
        private List<String> selectFields;
        private List<WizardFilter> filters;
        private List<String> sortableFields;
        private String defaultSortField;
        private String defaultSortDirection;
        private Integer defaultPageSize;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QueryExecutionResult {
        private List<Map<String, Object>> rows;
        private List<String> columns;
        private PageMeta pageMeta;
        private String renderedQuery;
        private long queryLatencyMs;
    }
}
