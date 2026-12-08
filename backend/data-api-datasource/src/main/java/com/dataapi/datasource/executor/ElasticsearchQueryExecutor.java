package com.dataapi.datasource.executor;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.model.PageMeta;
import com.dataapi.datasource.model.DatasourceModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NStringEntity;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Low-level Elasticsearch RestClient query executor supporting ES 7.10+ and 8.x (ADR-0006),
 * with index whitelist enforcement, script injection blocking, search_after cursor pagination,
 * and X-Opaque-Id cooperative task cancellation confirmation (ADR-0007).
 */
@Slf4j
public class ElasticsearchQueryExecutor {

    private static final Pattern PARAM_PLACEHOLDER = Pattern.compile("#\\{([a-zA-Z0-9_]+)}");
    private final ObjectMapper objectMapper;

    public ElasticsearchQueryExecutor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public QueryExecutionResult executeWizard(RestClient restClient,
                                              WizardConfig wizard,
                                              Map<String, Object> params,
                                              Set<String> allowedDatasets,
                                              GuardrailConfig guardrails,
                                              String requestId) {
        return executeWizard(restClient, wizard, params, allowedDatasets, guardrails, requestId, () -> {});
    }

    public QueryExecutionResult executeWizard(RestClient restClient,
                                              WizardConfig wizard,
                                              Map<String, Object> params,
                                              Set<String> allowedDatasets,
                                              GuardrailConfig guardrails,
                                              String requestId,
                                              Runnable beforeDispatch) {
        String index = wizard.getDatasetName();
        validateIndexAllowed(index, allowedDatasets);

        int maxPageSize = guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : 1000;
        int maxOffset = guardrails.getMaxOffset() != null ? guardrails.getMaxOffset() : 10000;
        int defaultSize = wizard.getDefaultPageSize() != null ? wizard.getDefaultPageSize() : 20;
        int pageSize = parseInt(params.get("pageSize"), defaultSize, 1, maxPageSize);
        String cursor = params.get("cursor") != null ? String.valueOf(params.get("cursor")) : null;

        ObjectNode root = objectMapper.createObjectNode();
        root.put("size", pageSize);

        boolean cursorMode = cursor != null && !cursor.isBlank() && Boolean.TRUE.equals(guardrails.getEnableCursor());
        int page = parseInt(params.get("page"), 1, 1, Integer.MAX_VALUE);
        if (cursorMode) {
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                root.set("search_after", objectMapper.readTree(decoded));
            } catch (Exception e) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid ES search_after cursor token");
            }
        } else {
            long from = (long) (page - 1) * pageSize;
            if (from + pageSize > maxOffset) {
                throw new BusinessException(ErrorCode.PAGINATION_DEPTH_EXCEEDED,
                        "Elasticsearch deep pagination (from + size = " + (from + pageSize) + ") exceeds limit " + maxOffset);
            }
            root.put("from", (int) from);
        }

        if (wizard.getSelectFields() != null && !wizard.getSelectFields().isEmpty()) {
            ArrayNode src = root.putArray("_source");
            wizard.getSelectFields().forEach(src::add);
        }

        ObjectNode boolNode = root.putObject("query").putObject("bool");
        ArrayNode must = boolNode.putArray("must");
        if (wizard.getFilters() != null) {
            for (WizardFilter f : wizard.getFilters()) {
                Object val = params.get(f.getParamName());
                if (val == null || (val instanceof String s && s.isBlank())) {
                    if (Boolean.TRUE.equals(f.getRequired())) {
                        throw new BusinessException(ErrorCode.PARAM_INVALID, "Missing required parameter: " + f.getParamName());
                    }
                    continue;
                }
                ObjectNode clause = objectMapper.createObjectNode();
                switch (f.getOperator().toUpperCase(Locale.ROOT)) {
                    case "EQ" -> clause.putObject("term").set(f.getColumn(), objectMapper.valueToTree(val));
                    case "MATCH" -> clause.putObject("match").set(f.getColumn(), objectMapper.valueToTree(val));
                    case "IN" -> {
                        Collection<?> items = val instanceof Collection<?> c ? c : List.of(val);
                        clause.putObject("terms").set(f.getColumn(), objectMapper.valueToTree(items));
                    }
                    case "GT" -> clause.putObject("range").putObject(f.getColumn()).set("gt", objectMapper.valueToTree(val));
                    case "GTE" -> clause.putObject("range").putObject(f.getColumn()).set("gte", objectMapper.valueToTree(val));
                    case "LT" -> clause.putObject("range").putObject(f.getColumn()).set("lt", objectMapper.valueToTree(val));
                    case "LTE" -> clause.putObject("range").putObject(f.getColumn()).set("lte", objectMapper.valueToTree(val));
                    default -> throw new BusinessException(ErrorCode.PARAM_INVALID, "Unsupported ES operator: " + f.getOperator());
                }
                must.add(clause);
            }
        }

        String sortField = params.get("sortField") != null ? String.valueOf(params.get("sortField")) : wizard.getDefaultSortField();
        if (sortField != null && !sortField.isBlank()) {
            if (wizard.getSortableFields() != null && !wizard.getSortableFields().contains(sortField)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Sort field not in whitelist: " + sortField);
            }
            String sortDir = params.get("sortDir") != null ? String.valueOf(params.get("sortDir")) : wizard.getDefaultSortDirection();
            ArrayNode sortArr = root.putArray("sort");
            sortArr.addObject().put(sortField, "DESC".equalsIgnoreCase(sortDir) ? "desc" : "asc");
            if (Boolean.TRUE.equals(guardrails.getEnableCursor())) {
                sortArr.addObject().put("_id", "asc");
            }
        }

        return executeRawDsl(restClient, index, root, page, pageSize, cursorMode, guardrails, requestId, beforeDispatch);
    }

    public QueryExecutionResult executeTemplate(RestClient restClient,
                                                String index,
                                                String dslTemplate,
                                                Map<String, Object> params,
                                                Set<String> allowedDatasets,
                                                GuardrailConfig guardrails,
                                                String requestId) {
        return executeTemplate(restClient, index, dslTemplate, params, allowedDatasets, guardrails, requestId, () -> {});
    }

    public QueryExecutionResult executeTemplate(RestClient restClient,
                                                String index,
                                                String dslTemplate,
                                                Map<String, Object> params,
                                                Set<String> allowedDatasets,
                                                GuardrailConfig guardrails,
                                                String requestId,
                                                Runnable beforeDispatch) {
        validateIndexAllowed(index, allowedDatasets);
        String rendered = renderTypedJsonTemplate(dslTemplate, params != null ? params : Map.of());
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(rendered);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.DSL_SECURITY_VIOLATION, "Rendered ES DSL is not valid JSON: " + e.getMessage(), e);
        }
        if (!(parsed instanceof ObjectNode dslNode)) {
            throw new BusinessException(ErrorCode.DSL_SECURITY_VIOLATION, "ES Query DSL root must be a JSON object");
        }
        auditDslNode(dslNode, guardrails);

        int maxPageSize = guardrails.getMaxPageSize() != null ? guardrails.getMaxPageSize() : 1000;
        int pageSize = dslNode.has("size") ? dslNode.get("size").asInt(20) : 20;
        if (pageSize > maxPageSize) {
            throw new BusinessException(ErrorCode.PAGINATION_DEPTH_EXCEEDED, "ES size exceeds limit " + maxPageSize);
        }
        int page = parseInt(params != null ? params.get("page") : null, 1, 1, Integer.MAX_VALUE);
        return executeRawDsl(restClient, index, dslNode, page, pageSize, dslNode.has("search_after"), guardrails, requestId, beforeDispatch);
    }

    public void validateIndexAllowed(String index, Set<String> allowedDatasets) {
        if (index == null || index.isBlank() || index.contains("*") || index.contains(",") || index.contains("..")) {
            throw new BusinessException(ErrorCode.DATASET_NOT_ALLOWED, "Wildcard or multi-index ES target is forbidden: " + index);
        }
        if (allowedDatasets == null || allowedDatasets.stream().noneMatch(a -> a.equalsIgnoreCase(index))) {
            throw new BusinessException(ErrorCode.DATASET_NOT_ALLOWED, "ES index is outside datasource whitelist: " + index);
        }
    }

    /**
     * Cooperative ES task cancel + poll confirmation by X-Opaque-Id (ADR-0007).
     */
    public boolean cancelAndConfirmByOpaqueId(RestClient restClient, String opaqueId) {
        try {
            Request listReq = new Request("GET", "/_tasks");
            listReq.addParameter("actions", "*search*");
            listReq.addParameter("detailed", "true");
            Response listResp = restClient.performRequest(listReq);
            JsonNode nodes = objectMapper.readTree(EntityUtils.toString(listResp.getEntity())).path("nodes");
            List<String> matchingTaskIds = new ArrayList<>();
            nodes.fields().forEachRemaining(nodeEntry -> {
                JsonNode tasks = nodeEntry.getValue().path("tasks");
                tasks.fields().forEachRemaining(taskEntry -> {
                    String hdr = taskEntry.getValue().path("headers").path("X-Opaque-Id").asText("");
                    if (opaqueId.equals(hdr)) {
                        matchingTaskIds.add(taskEntry.getKey());
                    }
                });
            });
            for (String taskId : matchingTaskIds) {
                restClient.performRequest(new Request("POST", "/_tasks/" + taskId + "/_cancel"));
            }
            for (String taskId : matchingTaskIds) {
                try {
                    restClient.performRequest(new Request("GET", "/_tasks/" + taskId));
                    return false; // still alive
                } catch (ResponseException re) {
                    if (re.getResponse().getStatusLine().getStatusCode() != 404) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Failed to confirm ES task cancellation for opaqueId={}", opaqueId, e);
            return false;
        }
    }

    private QueryExecutionResult executeRawDsl(RestClient restClient,
                                               String index,
                                               ObjectNode dsl,
                                               int page,
                                               int pageSize,
                                               boolean cursorMode,
                                               GuardrailConfig guardrails,
                                               String requestId,
                                               Runnable beforeDispatch) {
        long start = System.currentTimeMillis();
        int timeoutMs = guardrails.getQueryTimeoutMs() != null ? guardrails.getQueryTimeoutMs() : 10000;
        try {
            String dslJson = objectMapper.writeValueAsString(dsl);
            Request req = new Request("POST", "/" + index + "/_search");
            req.addParameter("timeout", timeoutMs + "ms");
            req.setEntity(new NStringEntity(dslJson, ContentType.APPLICATION_JSON));
            RequestOptions.Builder opts = RequestOptions.DEFAULT.toBuilder();
            if (requestId != null) {
                opts.addHeader("X-Opaque-Id", requestId);
            }
            req.setOptions(opts);

            beforeDispatch.run();
            Response resp = restClient.performRequest(req);
            JsonNode body = objectMapper.readTree(EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8));
            if (body.path("timed_out").asBoolean(false)) {
                throw new BusinessException(ErrorCode.QUERY_TIMEOUT, "Elasticsearch search timed out on origin");
            }

            JsonNode hitsRoot = body.path("hits");
            long total = hitsRoot.path("total").isObject()
                    ? hitsRoot.path("total").path("value").asLong(0)
                    : hitsRoot.path("total").asLong(0);

            List<Map<String, Object>> rows = new ArrayList<>();
            JsonNode lastSort = null;
            for (JsonNode hit : hitsRoot.path("hits")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> row = objectMapper.convertValue(hit.path("_source"), LinkedHashMap.class);
                if (row == null) {
                    row = new LinkedHashMap<>();
                }
                row.putIfAbsent("_id", hit.path("_id").asText());
                rows.add(row);
                if (hit.has("sort")) {
                    lastSort = hit.get("sort");
                }
            }

            String nextCursor = null;
            if (Boolean.TRUE.equals(guardrails.getEnableCursor()) && lastSort != null && rows.size() == pageSize) {
                nextCursor = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(objectMapper.writeValueAsBytes(lastSort));
            }

            long latency = System.currentTimeMillis() - start;
            java.util.LinkedHashSet<String> columns = new java.util.LinkedHashSet<>();
            for (Map<String, Object> row : rows) {
                columns.addAll(row.keySet());
            }
            return QueryExecutionResult.builder()
                    .rows(rows)
                    .columns(new ArrayList<>(columns))
                    .renderedQuery(dslJson)
                    .queryLatencyMs(latency)
                    .pageMeta(PageMeta.builder()
                            .mode(cursorMode ? "CURSOR" : "OFFSET")
                            .page(cursorMode ? null : page)
                            .pageSize(pageSize)
                            .total(total)
                            .hasMore(rows.size() == pageSize)
                            .nextCursor(nextCursor)
                            .build())
                    .build();
        } catch (BusinessException e) {
            throw e;
        } catch (ResponseException e) {
            int status = e.getResponse().getStatusLine().getStatusCode();
            if (status == 429 || status == 502 || status == 503 || status == 504) {
                // Propagate cluster-level failure so outer Datasource CircuitBreaker records it (ADR-0007)
                throw new com.dataapi.common.error.DatasourceConnectivityException("Elasticsearch cluster failure status=" + status, e);
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Elasticsearch query error (" + status + "): " + e.getMessage(), e);
        } catch (IOException e) {
            throw new com.dataapi.common.error.DatasourceConnectivityException("Elasticsearch connectivity failure", e);
        }
    }

    private String renderTypedJsonTemplate(String template, Map<String, Object> params) {
        Matcher m = PARAM_PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            if (!params.containsKey(key)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Missing template parameter: " + key);
            }
            try {
                String jsonLiteral = objectMapper.writeValueAsString(params.get(key));
                m.appendReplacement(sb, Matcher.quoteReplacement(jsonLiteral));
            } catch (Exception e) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Cannot serialize parameter: " + key);
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private void auditDslNode(JsonNode node, GuardrailConfig guardrails) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                if (key.equals("script") || key.equals("script_fields") || key.equals("painless")) {
                    throw new BusinessException(ErrorCode.DSL_SECURITY_VIOLATION,
                            "Script execution in ES Query DSL is forbidden: " + entry.getKey());
                }
                auditDslNode(entry.getValue(), guardrails);
            }
            long from = node.path("from").asLong(0);
            long size = node.path("size").asLong(20);
            int maxOffset = guardrails.getMaxOffset() != null ? guardrails.getMaxOffset() : 10000;
            if (from + size > maxOffset) {
                throw new BusinessException(ErrorCode.PAGINATION_DEPTH_EXCEEDED,
                        "Elasticsearch from + size (" + (from + size) + ") exceeds limit " + maxOffset);
            }
        } else if (node.isArray()) {
            for (JsonNode elem : node) {
                auditDslNode(elem, guardrails);
            }
        }
    }

    private int parseInt(Object val, int defaultVal, int min, int max) {
        if (val == null) {
            return defaultVal;
        }
        try {
            int parsed = Integer.parseInt(String.valueOf(val));
            if (parsed < min || parsed > max) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Parameter out of range");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Invalid integer parameter: " + val);
        }
    }
}
