package com.dataapi.datasource.executor;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.PageMeta;
import com.dataapi.datasource.model.DatasourceModels.*;
import com.dataapi.datasource.security.SqlSecurityAuditor;
import com.dataapi.datasource.security.SqlTemplateGuard;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

/**
 * Executes read-only MySQL queries (WIZARD or MyBatis XMLLanguageDriver TEMPLATE mode) with AST auditing,
 * server-side MAX_EXECUTION_TIME, and CONNECTION_ID tracking for origin termination confirmation.
 */
@Slf4j
public class MySqlQueryExecutor {

    private final Configuration mybatisConfig = new Configuration();
    private final XMLLanguageDriver xmlLanguageDriver = new XMLLanguageDriver();
    private final SqlSecurityAuditor sqlAuditor = new SqlSecurityAuditor();

    public QueryExecutionResult executeWizard(DataSource dataSource,
                                              WizardConfig wizard,
                                              Map<String, Object> params,
                                              Set<String> allowedDatasets,
                                              GuardrailConfig guardrails,
                                              int maxExecutionMs) {
        return executeWizard(dataSource, wizard, params, allowedDatasets, guardrails, maxExecutionMs, null);
    }

    public QueryExecutionResult executeWizard(DataSource dataSource,
                                              WizardConfig wizard,
                                              Map<String, Object> params,
                                              Set<String> allowedDatasets,
                                              GuardrailConfig guardrails,
                                              int maxExecutionMs,
                                              MySqlExecutionTracker tracker) {
        return executeWizard(dataSource, wizard, params, allowedDatasets, guardrails, maxExecutionMs, tracker, () -> {});
    }

    public QueryExecutionResult executeWizard(DataSource dataSource,
                                              WizardConfig wizard,
                                              Map<String, Object> params,
                                              Set<String> allowedDatasets,
                                              GuardrailConfig guardrails,
                                              int maxExecutionMs,
                                              MySqlExecutionTracker tracker,
                                              Runnable beforeDispatch) {
        int page = parseIntParam(params.get("page"), 1, 1, Integer.MAX_VALUE);
        int defaultSize = wizard.getDefaultPageSize() != null ? wizard.getDefaultPageSize() : 20;
        int maxPageSize = guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : 1000;
        int maxOffset = guardrails.getMaxOffset() != null ? guardrails.getMaxOffset() : 10000;
        int pageSize = parseIntParam(params.get("pageSize"), defaultSize, 1, maxPageSize);
        long offset = (long) (page - 1) * pageSize;
        if (offset + pageSize > maxOffset) {
            throw new BusinessException(ErrorCode.PAGINATION_DEPTH_EXCEEDED,
                    "Offset pagination depth (" + (offset + pageSize) + ") exceeds limit " + maxOffset);
        }

        String table = sanitizeIdentifier(wizard.getDatasetName());
        String columns = (wizard.getSelectFields() == null || wizard.getSelectFields().isEmpty())
                ? "*"
                : wizard.getSelectFields().stream()
                .map(c -> "`" + sanitizeIdentifier(c) + "`")
                .reduce((a, b) -> a + ", " + b).orElse("*");

        StringBuilder sql = new StringBuilder("SELECT ").append(columns).append(" FROM `").append(table).append("`");
        List<Object> bindValues = new ArrayList<>();
        List<String> predicates = new ArrayList<>();

        if (wizard.getFilters() != null) {
            for (WizardFilter f : wizard.getFilters()) {
                Object val = params.get(f.getParamName());
                if (val == null || (val instanceof String s && s.isBlank())) {
                    if (Boolean.TRUE.equals(f.getRequired())) {
                        throw new BusinessException(ErrorCode.PARAM_INVALID, "Missing required parameter: " + f.getParamName());
                    }
                    continue;
                }
                String col = "`" + sanitizeIdentifier(f.getColumn()) + "`";
                switch (f.getOperator().toUpperCase(Locale.ROOT)) {
                    case "EQ" -> { predicates.add(col + " = ?"); bindValues.add(val); }
                    case "NE" -> { predicates.add(col + " <> ?"); bindValues.add(val); }
                    case "GT" -> { predicates.add(col + " > ?"); bindValues.add(val); }
                    case "GTE" -> { predicates.add(col + " >= ?"); bindValues.add(val); }
                    case "LT" -> { predicates.add(col + " < ?"); bindValues.add(val); }
                    case "LTE" -> { predicates.add(col + " <= ?"); bindValues.add(val); }
                    case "LIKE" -> { predicates.add(col + " LIKE ?"); bindValues.add("%" + val + "%"); }
                    case "IN" -> {
                        Collection<?> items = val instanceof Collection<?> c ? c : List.of(val);
                        if (items.isEmpty()) {
                            continue;
                        }
                        String placeholders = String.join(", ", Collections.nCopies(items.size(), "?"));
                        predicates.add(col + " IN (" + placeholders + ")");
                        bindValues.addAll(items);
                    }
                    default -> throw new BusinessException(ErrorCode.PARAM_INVALID, "Unsupported filter operator: " + f.getOperator());
                }
            }
        }
        if (!predicates.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", predicates));
        }

        // Strict sort column whitelist
        String requestedSort = params.get("sortField") != null ? String.valueOf(params.get("sortField")) : wizard.getDefaultSortField();
        if (requestedSort != null && !requestedSort.isBlank()) {
            if (wizard.getSortableFields() != null && !wizard.getSortableFields().contains(requestedSort)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Sort field not in whitelist: " + requestedSort);
            }
            String dir = params.get("sortDir") != null ? String.valueOf(params.get("sortDir")) : wizard.getDefaultSortDirection();
            String safeDir = "DESC".equalsIgnoreCase(dir) ? "DESC" : "ASC";
            sql.append(" ORDER BY `").append(sanitizeIdentifier(requestedSort)).append("` ").append(safeDir);
        }

        sql.append(" LIMIT ?, ?");
        bindValues.add(offset);
        bindValues.add(pageSize + 1);

        String finalSql = sql.toString();
        sqlAuditor.auditAndExtractTables(finalSql, allowedDatasets);
        return runPrepared(dataSource, finalSql, bindValues, page, pageSize, guardrails, maxExecutionMs, tracker, beforeDispatch);
    }

    public QueryExecutionResult executeTemplate(DataSource dataSource,
                                                String queryTemplate,
                                                Map<String, Object> params,
                                                Set<String> allowedDatasets,
                                                GuardrailConfig guardrails,
                                                int maxExecutionMs) {
        return executeTemplate(dataSource, queryTemplate, params, allowedDatasets, guardrails, maxExecutionMs, null);
    }

    public QueryExecutionResult executeTemplate(DataSource dataSource,
                                                String queryTemplate,
                                                Map<String, Object> params,
                                                Set<String> allowedDatasets,
                                                GuardrailConfig guardrails,
                                                int maxExecutionMs,
                                                MySqlExecutionTracker tracker) {
        return executeTemplate(dataSource, queryTemplate, params, allowedDatasets, guardrails, maxExecutionMs, tracker, () -> {});
    }

    public QueryExecutionResult executeTemplate(DataSource dataSource,
                                                String queryTemplate,
                                                Map<String, Object> params,
                                                Set<String> allowedDatasets,
                                                GuardrailConfig guardrails,
                                                int maxExecutionMs,
                                                MySqlExecutionTracker tracker,
                                                Runnable beforeDispatch) {
        sqlAuditor.rejectRawInterpolation(queryTemplate);

        int maxPageSize = guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : 1000;
        int maxOffset = guardrails.getMaxOffset() != null ? guardrails.getMaxOffset() : 10000;
        SqlTemplateGuard.validate(queryTemplate);

        int page = parseIntParam(params.get("page"), 1, 1, Integer.MAX_VALUE);
        int pageSize = parseIntParam(params.get("pageSize"), 20, 1, maxPageSize);
        long offset = (long) (page - 1) * pageSize;
        if (offset + pageSize > maxOffset) {
            throw new BusinessException(ErrorCode.PAGINATION_DEPTH_EXCEEDED,
                    "Offset pagination depth (" + (offset + pageSize) + ") exceeds limit " + maxOffset);
        }

        Map<String, Object> evalParams = new HashMap<>(params != null ? params : Map.of());
        evalParams.put("page", page);
        evalParams.put("pageSize", pageSize);
        evalParams.put("offset", offset);

        String scriptXml = queryTemplate.trim().startsWith("<script>")
                ? queryTemplate
                : "<script>" + queryTemplate + "</script>";
        SqlSource sqlSource = xmlLanguageDriver.createSqlSource(mybatisConfig, scriptXml, Map.class);
        BoundSql boundSql = sqlSource.getBoundSql(evalParams);
        String renderedSql = boundSql.getSql().trim();
        sqlAuditor.auditAndExtractTables(renderedSql, allowedDatasets);

        List<Object> bindValues = new ArrayList<>();
        MetaObject metaObject = mybatisConfig.newMetaObject(evalParams);
        for (ParameterMapping pm : boundSql.getParameterMappings()) {
            String prop = pm.getProperty();
            if (boundSql.hasAdditionalParameter(prop)) {
                bindValues.add(boundSql.getAdditionalParameter(prop));
            } else {
                bindValues.add(metaObject.getValue(prop));
            }
        }
        // Wrap with outer safety LIMIT + OFFSET when template didn't specify LIMIT
        String execSql;
        if (sqlAuditor.hasTopLevelLimitOrOffset(renderedSql)) {
            execSql = renderedSql;
        } else {
            execSql = "SELECT * FROM (" + renderedSql + ") _t LIMIT ?, ?";
            bindValues.add(offset);
            bindValues.add(pageSize + 1);
        }

        return runPrepared(dataSource, execSql, bindValues, page, pageSize, guardrails, maxExecutionMs, tracker, beforeDispatch);
    }

    private QueryExecutionResult runPrepared(DataSource dataSource,
                                             String sql,
                                             List<Object> params,
                                             int page,
                                             int pageSize,
                                             GuardrailConfig guardrails,
                                             int maxExecutionMs,
                                             MySqlExecutionTracker tracker,
                                             Runnable beforeDispatch) {
        long start = System.currentTimeMillis();
        int timeoutMs = Math.min(
                guardrails.getQueryTimeoutMs() != null ? guardrails.getQueryTimeoutMs() : 10000,
                maxExecutionMs > 0 ? maxExecutionMs : 30000);
        int timeoutSec = Math.max(1, (int) Math.ceil(timeoutMs / 1000.0));
        int maxRows = (guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : 1000) + 1;
        String taggedSql = tracker != null ? tracker.tagSql(sql) : sql;
        boolean completedNormally = false;

        try (Connection conn = dataSource.getConnection()) {
            long connectionId = -1L;
            if (tracker != null) {
                try (Statement idStmt = conn.createStatement();
                     ResultSet idRs = idStmt.executeQuery("SELECT CONNECTION_ID()")) {
                    if (idRs.next()) {
                        connectionId = idRs.getLong(1);
                    }
                } catch (SQLException ignored) {
                    log.debug("Failed to read MySQL CONNECTION_ID()");
                }
            }
            // Apply server-side MySQL MAX_EXECUTION_TIME for provable execution ceiling (ADR-0007)
            try (Statement sessionStmt = conn.createStatement()) {
                sessionStmt.execute("SET SESSION MAX_EXECUTION_TIME = " + timeoutMs);
            } catch (SQLException ignored) {
                log.debug("SET SESSION MAX_EXECUTION_TIME unsupported on target DB, relying on JDBC timeout");
            }

            try (PreparedStatement ps = conn.prepareStatement(taggedSql)) {
                if (tracker != null && connectionId > 0) {
                    tracker.bind(dataSource, connectionId, ps, conn);
                }
                ps.setQueryTimeout(timeoutSec);
                ps.setMaxRows(maxRows);
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                beforeDispatch.run();
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    List<String> columns = new ArrayList<>(colCount);
                    for (int c = 1; c <= colCount; c++) {
                        columns.add(rsmd.getColumnLabel(c));
                    }
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>(colCount);
                        for (int c = 1; c <= colCount; c++) {
                            row.put(columns.get(c - 1), rs.getObject(c));
                        }
                        rows.add(row);
                    }
                    boolean hasMore = rows.size() > pageSize;
                    if (hasMore) {
                        rows = rows.subList(0, pageSize);
                    }
                    long latency = System.currentTimeMillis() - start;
                    completedNormally = true;
                    return QueryExecutionResult.builder()
                            .rows(rows)
                            .columns(columns)
                            .renderedQuery(sql)
                            .queryLatencyMs(latency)
                            .pageMeta(PageMeta.builder()
                                    .mode("OFFSET")
                                    .page(page)
                                    .pageSize(pageSize)
                                    .hasMore(hasMore)
                                    .build())
                            .build();
                }
            } finally {
                if (tracker != null) {
                    tracker.closeConnection(conn, completedNormally);
                }
            }
        } catch (SQLTimeoutException e) {
            throw new BusinessException(ErrorCode.QUERY_TIMEOUT, "MySQL query exceeded timeout " + timeoutMs + "ms", e);
        } catch (SQLTransientConnectionException e) {
            // Propagate connectivity exceptions as-is so outer Datasource CircuitBreaker records them (ADR-0007)
            throw new com.dataapi.common.error.DatasourceConnectivityException("MySQL datasource connectivity failure", e);
        } catch (SQLException e) {
            if (e.getErrorCode() == 3024) { // ER_QUERY_TIMEOUT from MAX_EXECUTION_TIME
                throw new BusinessException(ErrorCode.QUERY_TIMEOUT, "MySQL MAX_EXECUTION_TIME exceeded", e);
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "MySQL query execution failed: " + e.getMessage(), e);
        }
    }

    private String sanitizeIdentifier(String identifier) {
        if (identifier == null || !identifier.matches("^[a-zA-Z0-9_]+$")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid SQL identifier: " + identifier);
        }
        return identifier;
    }

    private int parseIntParam(Object val, int defaultVal, int min, int max) {
        if (val == null) {
            return defaultVal;
        }
        try {
            int parsed = Integer.parseInt(String.valueOf(val));
            if (parsed < min || parsed > max) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter out of range [" + min + ", " + max + "]");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid integer parameter: " + val);
        }
    }
}
