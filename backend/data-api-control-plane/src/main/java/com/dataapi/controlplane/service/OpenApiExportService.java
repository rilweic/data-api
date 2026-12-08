package com.dataapi.controlplane.service;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.validation.ParamSchemaValidator.ParamDef;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.Workspace;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.WorkspaceMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class OpenApiExportService {

    private final ApiVersionMapper apiVersionMapper;
    private final DataApiMapper dataApiMapper;
    private final WorkspaceMapper workspaceMapper;
    private final ObjectMapper objectMapper;

    @Value("${data-api.gateway-public-base-url:http://127.0.0.1:8081}")
    private String defaultGatewayBaseUrl;

    @Data
    @Builder
    public static class ApiDocBundle {
        private Long apiVersionId;
        private String fullPath;
        private String httpMethod;
        private String openApiJson;
        private Map<String, String> codeSnippets;
    }

    public ApiDocBundle generateForVersion(Long apiVersionId, String gatewayBaseUrl) {
        ApiVersion ver = apiVersionMapper.selectById(apiVersionId);
        if (ver == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found");
        if (!Set.of("PUBLISHED", "DEPRECATED").contains(ver.getStatus())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "Published API Version not found");
        }
        DataApi api = dataApiMapper.selectById(ver.getApiId());
        Workspace ws = workspaceMapper.selectById(api.getWorkspaceId());
        String normalizedPath = api.getApiPath().startsWith("/") ? api.getApiPath() : "/" + api.getApiPath();
        String fullPath = "/api/" + ws.getCode() + "/" + ver.getVersionTag() + normalizedPath;
        String configuredBaseUrl = gatewayBaseUrl != null && !gatewayBaseUrl.isBlank()
                ? gatewayBaseUrl : defaultGatewayBaseUrl;
        String baseUrl = configuredBaseUrl.replaceAll("/+$", "");
        List<ParamDef> params = readParams(ver.getParamSchema());

        Operation op = new Operation()
                .summary(api.getName())
                .description(api.getDescription())
                .operationId(api.getCode() + "_" + ver.getVersionTag())
                .responses(responses(ver));
        if ("POST".equalsIgnoreCase(api.getHttpMethod())) {
            op.requestBody(requestBody(params));
        } else {
            addQueryParameters(op, params);
        }

        PathItem pathItem = new PathItem();
        if ("POST".equalsIgnoreCase(api.getHttpMethod())) pathItem.post(op); else pathItem.get(op);
        OpenAPI openApi = new OpenAPI()
                .openapi("3.0.3")
                .info(new Info().title(api.getName() + " (" + ver.getVersionTag() + ")")
                        .version(ver.getVersionTag()).description(api.getDescription()))
                .paths(new Paths().addPathItem(fullPath, pathItem))
                .components(new Components()
                        .addSecuritySchemes("BearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"))
                        .addSecuritySchemes("HmacAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER).name("X-App-Key")))
                .security(List.of(new SecurityRequirement().addList("BearerAuth"),
                        new SecurityRequirement().addList("HmacAuth")));

        Map<String, Object> sample = sampleParams(params);
        boolean post = "POST".equalsIgnoreCase(api.getHttpMethod());
        String canonicalQuery = post ? "" : canonicalQuery(sample);
        String encodedQuery = post ? "" : encodedQuery(sample);
        String bodyJson = post ? toJson(sample) : "";
        String fullUrl = baseUrl + fullPath + (encodedQuery.isBlank() ? "" : "?" + encodedQuery);
        return ApiDocBundle.builder()
                .apiVersionId(ver.getId())
                .fullPath(fullPath)
                .httpMethod(api.getHttpMethod())
                .openApiJson(Json.pretty(openApi))
                .codeSnippets(Map.of(
                        "curl", curlSnippet(baseUrl, fullPath, fullUrl, api.getHttpMethod(), bodyJson),
                        "python", pythonSnippet(fullPath, fullUrl, api.getHttpMethod(), canonicalQuery, bodyJson),
                        "java", javaSnippet(baseUrl, fullPath, api.getHttpMethod(), sample, canonicalQuery,
                                encodedQuery, bodyJson)))
                .build();
    }

    private void addQueryParameters(Operation op, List<ParamDef> params) {
        op.addParametersItem(queryParam("page", 1, false));
        op.addParametersItem(queryParam("pageSize", 20, false));
        for (ParamDef param : params) {
            if (param.getName() == null || param.getName().isBlank()
                    || Set.of("page", "pageSize").contains(param.getName())) continue;
            op.addParametersItem(new Parameter().name(param.getName()).in("query")
                    .required(Boolean.TRUE.equals(param.getRequired()))
                    .description(param.getPattern() != null ? "Pattern: " + param.getPattern() : null)
                    .schema(schemaFor(param)));
        }
    }

    private Parameter queryParam(String name, int defaultValue, boolean required) {
        return new Parameter().name(name).in("query").required(required)
                .schema(new IntegerSchema()._default(defaultValue));
    }

    private RequestBody requestBody(List<ParamDef> params) {
        ObjectSchema body = new ObjectSchema();
        body.addProperty("page", new IntegerSchema()._default(1));
        body.addProperty("pageSize", new IntegerSchema()._default(20));
        List<String> required = new ArrayList<>();
        for (ParamDef param : params) {
            if (param.getName() == null || param.getName().isBlank()) continue;
            if (!Set.of("page", "pageSize").contains(param.getName())) {
                body.addProperty(param.getName(), schemaFor(param));
            }
            if (Boolean.TRUE.equals(param.getRequired())) required.add(param.getName());
        }
        if (!required.isEmpty()) body.setRequired(required);
        return new RequestBody().required(true).content(new Content().addMediaType("application/json",
                new MediaType().schema(body)));
    }

    private Schema<?> schemaFor(ParamDef param) {
        Schema<?> schema = switch (param.getType() == null ? "STRING" : param.getType().toUpperCase(Locale.ROOT)) {
            case "INTEGER" -> new IntegerSchema().format("int64");
            case "NUMBER" -> new NumberSchema();
            case "BOOLEAN" -> new BooleanSchema();
            case "ARRAY" -> new ArraySchema().items(new StringSchema());
            default -> new StringSchema();
        };
        if (param.getDefaultValue() != null) schema.setDefault(param.getDefaultValue());
        if (param.getPattern() != null && !param.getPattern().isBlank()) schema.setPattern(param.getPattern());
        return schema;
    }

    private ApiResponses responses(ApiVersion ver) {
        ArraySchema dataSchema = new ArraySchema();
        dataSchema.setItems(responseSchema(ver.getResponseSchema()));
        ObjectSchema pageSchema = new ObjectSchema();
        pageSchema.addProperty("page", new IntegerSchema());
        pageSchema.addProperty("pageSize", new IntegerSchema());
        pageSchema.addProperty("hasMore", new BooleanSchema());
        pageSchema.addProperty("nextCursor", new StringSchema());
        ObjectSchema envelope = new ObjectSchema();
        envelope.addProperty("code", new StringSchema().example("0"));
        envelope.addProperty("message", new StringSchema().example("ok"));
        envelope.addProperty("requestId", new StringSchema().example("req_123456"));
        envelope.addProperty("data", dataSchema);
        envelope.addProperty("page", pageSchema);
        ApiResponses responses = new ApiResponses().addApiResponse("200",
                new io.swagger.v3.oas.models.responses.ApiResponse().description("Successful response")
                        .content(new Content().addMediaType("application/json", new MediaType().schema(envelope))));
        Map<String, String> errors = new LinkedHashMap<>();
        errors.put("400", "Invalid parameter, pagination depth, dataset whitelist, or query security violation");
        errors.put("401", "Authentication, credential, signature, or replay validation failed");
        errors.put("403", "Consumer App has no approved Subscription for this API Version");
        errors.put("404", "API Version not found or offline");
        errors.put("429", "Rate limit or Subscription quota exceeded");
        errors.put("503", "Circuit breaker, concurrency lease, snapshot lease, or strict Redis guard unavailable");
        errors.put("504", "Origin query timeout");
        errors.forEach((code, description) -> responses.addApiResponse(code,
                new io.swagger.v3.oas.models.responses.ApiResponse().description(description)));
        return responses;
    }

    private Schema<?> responseSchema(String json) {
        if (json == null || json.isBlank()) return new ObjectSchema();
        try {
            return Json.mapper().readValue(json, Schema.class);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Invalid response_schema definition", e);
        }
    }

    private List<ParamDef> readParams(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Invalid param_schema definition", e);
        }
    }

    private Map<String, Object> sampleParams(List<ParamDef> params) {
        Map<String, Object> sample = new TreeMap<>();
        sample.put("page", 1);
        sample.put("pageSize", 20);
        for (ParamDef param : params) {
            if (param.getName() == null || param.getName().isBlank()) continue;
            Object value = param.getDefaultValue() != null ? param.getDefaultValue() : sampleValue(param.getType());
            sample.put(param.getName(), value);
        }
        return sample;
    }

    private Object sampleValue(String type) {
        return switch (type == null ? "STRING" : type.toUpperCase(Locale.ROOT)) {
            case "INTEGER" -> 1;
            case "NUMBER" -> 1.5;
            case "BOOLEAN" -> true;
            case "ARRAY" -> List.of("value");
            default -> "value";
        };
    }

    private String canonicalQuery(Map<String, Object> sample) {
        return sample.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
    }

    private String encodedQuery(Map<String, Object> sample) {
        return sample.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(String.valueOf(e.getValue())))
                .collect(Collectors.joining("&"));
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String curlSnippet(String baseUrl, String fullPath, String fullUrl, String method, String bodyJson) {
        StringBuilder snippet = new StringBuilder(String.format("""
                TOKEN=$(curl -sS -X POST "%s/oauth/token" \\
                  -H "Content-Type: application/json" \\
                  -d '{"grantType":"client_credentials","clientSecret":"YOUR_APP_SECRET","clientId":"YOUR_APP_KEY"}' \\
                  | jq -r '.data.access_token')

                curl -sS -X %s "%s" \\
                  -H "Authorization: Bearer $TOKEN"
                """, baseUrl, method, fullUrl).stripTrailing());
        if (!bodyJson.isBlank()) {
            snippet.append(" \\\n  -H \"Content-Type: application/json\" \\\n")
                    .append("  -d '").append(shellQuote(bodyJson)).append("'\n");
        } else {
            snippet.append('\n');
        }
        return snippet.toString();
    }

    private String pythonSnippet(String fullPath, String fullUrl, String method, String canonicalQuery, String bodyJson) {
        String payload = bodyJson.isBlank() ? "{}" : bodyJson;
        return String.format("""
                import hashlib, hmac, json, time, uuid, requests

                app_key = "YOUR_APP_KEY"
                app_secret = "YOUR_APP_SECRET"
                ts = str(int(time.time()))
                nonce = str(uuid.uuid4())
                path = %s
                query = %s
                body = json.dumps(json.loads(%s), separators=(",", ":"), ensure_ascii=False).encode() if %s else b""
                body_hash = hashlib.sha256(body).hexdigest()
                canonical = f"%s\\n{path}\\n{query}\\n{body_hash}\\n{ts}\\n{nonce}"
                signature = hmac.new(app_secret.encode(), canonical.encode(), hashlib.sha256).hexdigest()
                headers = {"X-App-Key": app_key, "X-Timestamp": ts, "X-Nonce": nonce,
                           "X-Signature": signature, "Content-Type": "application/json"}
                response = requests.request(%s, %s, data=body or None, headers=headers)
                response.raise_for_status()
                print(response.json())
                """, pythonString(fullPath), pythonString(canonicalQuery), pythonString(payload), bodyJson.isBlank() ? "False" : "True",
                method.toUpperCase(Locale.ROOT), pythonString(method), pythonString(fullUrl));
    }

    private String javaSnippet(String baseUrl, String fullPath, String method, Map<String, Object> sample,
                               String canonicalQuery, String encodedQuery, String bodyJson) {
        StringBuilder queryLines = new StringBuilder();
        if (canonicalQuery.isBlank()) {
            queryLines.append("        Map<String, String> queryParams = Map.of();\n");
        } else {
            queryLines.append("        Map<String, String> queryParams = new TreeMap<>();\n");
            sample.forEach((key, value) -> queryLines.append("        queryParams.put(")
                    .append(javaString(key)).append(", ").append(javaString(String.valueOf(value))).append(");\n"));
        }
        String body = bodyJson.isBlank() ? "" : bodyJson;
        String url = baseUrl + fullPath + (encodedQuery.isBlank() ? "" : "?" + encodedQuery);
        String requestPublisher = bodyJson.isBlank()
                ? "builder.GET();" : "builder.header(\"Content-Type\", \"application/json\").POST(HttpRequest.BodyPublishers.ofByteArray(body));";
        return String.format("""
                import com.dataapi.common.auth.HmacAuthUtil;
                import java.net.http.*;
                import java.nio.charset.StandardCharsets;
                import java.time.Instant;
                import java.util.*;

                public class DataApiExample {
                    public static void main(String[] args) throws Exception {
                        String appKey = "YOUR_APP_KEY";
                        String appSecret = "YOUR_APP_SECRET";
                        long timestamp = Instant.now().getEpochSecond();
                        String nonce = UUID.randomUUID().toString();
                %s        byte[] body = %s.getBytes(StandardCharsets.UTF_8);
                        String canonical = HmacAuthUtil.canonicalPayload(%s, %s, queryParams, body, timestamp, nonce);
                        String signature = HmacAuthUtil.sign(appSecret, canonical);
                        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(%s))
                                .header("X-App-Key", appKey).header("X-Timestamp", String.valueOf(timestamp))
                                .header("X-Nonce", nonce).header("X-Signature", signature);
                        %s
                        HttpResponse<String> response = HttpClient.newHttpClient().send(builder.build(),
                                HttpResponse.BodyHandlers.ofString());
                        System.out.println(response.body());
                    }
                }
                """, queryLines, javaString(body), javaString(method), javaString(fullPath), javaString(url), requestPublisher);
    }

    private String shellQuote(String value) {
        return value.replace("'", "'\"'\"'");
    }

    private String pythonString(String value) {
        return toJson(value);
    }

    private String javaString(String value) {
        return toJson(value);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
