package com.dataapi.controlplane.service;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.domain.entity.ApiVersion;
import com.dataapi.domain.entity.DataApi;
import com.dataapi.domain.entity.Workspace;
import com.dataapi.domain.mapper.ApiVersionMapper;
import com.dataapi.domain.mapper.DataApiMapper;
import com.dataapi.domain.mapper.WorkspaceMapper;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Dynamically generates standard OpenAPI 3.0.3 JSON (via swagger-core) and ready-to-run
 * curl / Java / Python snippets (Bearer JWT + HMAC-SHA256) for published API Versions.
 */
@Service
@RequiredArgsConstructor
public class OpenApiExportService {

    private final ApiVersionMapper apiVersionMapper;
    private final DataApiMapper dataApiMapper;
    private final WorkspaceMapper workspaceMapper;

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
        if (ver == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "API Version not found: " + apiVersionId);
        }
        DataApi api = dataApiMapper.selectById(ver.getApiId());
        Workspace ws = workspaceMapper.selectById(api.getWorkspaceId());

        String normalizedPath = api.getApiPath().startsWith("/") ? api.getApiPath() : "/" + api.getApiPath();
        String fullPath = "/api/" + ws.getCode() + "/" + ver.getVersionTag() + normalizedPath;
        String baseUrl = (gatewayBaseUrl != null && !gatewayBaseUrl.isBlank()) ? gatewayBaseUrl : "http://127.0.0.1:8081";

        Operation op = new Operation()
                .summary(api.getName())
                .description(api.getDescription())
                .operationId(api.getCode() + "_" + ver.getVersionTag())
                .addParametersItem(new Parameter().name("page").in("query").schema(new StringSchema()._default("1")))
                .addParametersItem(new Parameter().name("pageSize").in("query").schema(new StringSchema()._default("20")))
                .responses(new ApiResponses()
                        .addApiResponse("200", new io.swagger.v3.oas.models.responses.ApiResponse()
                                .description("Standard Data API Envelope")
                                .content(new Content().addMediaType("application/json",
                                        new MediaType().schema(new ObjectSchema()
                                                .addProperty("code", new StringSchema().example("0"))
                                                .addProperty("message", new StringSchema().example("ok"))
                                                .addProperty("requestId", new StringSchema().example("req_123456"))
                                                .addProperty("data", new ObjectSchema())))))
                        .addApiResponse("429", new io.swagger.v3.oas.models.responses.ApiResponse()
                                .description("Rate limit or subscription quota exceeded"))
                        .addApiResponse("503", new io.swagger.v3.oas.models.responses.ApiResponse()
                                .description("Circuit breaker open or physical concurrency ceiling reached")));

        PathItem pathItem = new PathItem();
        if ("POST".equalsIgnoreCase(api.getHttpMethod())) {
            pathItem.post(op);
        } else {
            pathItem.get(op);
        }

        OpenAPI openApi = new OpenAPI()
                .openapi("3.0.3")
                .info(new Info()
                        .title(api.getName() + " (" + ver.getVersionTag() + ")")
                        .version(ver.getVersionTag())
                        .description("Read-only Data API published by Data API Platform"))
                .paths(new Paths().addPathItem(fullPath, pathItem))
                .components(new Components()
                        .addSecuritySchemes("BearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT"))
                        .addSecuritySchemes("HmacAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-App-Key")))
                .security(List.of(
                        new SecurityRequirement().addList("BearerAuth"),
                        new SecurityRequirement().addList("HmacAuth")));

        String openApiJson = Json.pretty(openApi);
        String fullUrl = baseUrl + fullPath;

        String curlSnippet = String.format("""
                # 1) Exchange AppKey/AppSecret for a short-lived Bearer JWT
                TOKEN=$(curl -s -X POST "%s/oauth/token" \\
                  -H "Content-Type: application/json" \\
                  -d '{"grantType":"client_credentials","clientId":"YOUR_APP_KEY","clientSecret":"YOUR_APP_SECRET"}' \\
                  | jq -r '.data.access_token')

                # 2) Invoke %s %s
                curl -X %s "%s?page=1&pageSize=20" \\
                  -H "Authorization: Bearer $TOKEN"
                """, baseUrl, api.getHttpMethod(), fullPath, api.getHttpMethod(), fullUrl);

        String pythonSnippet = String.format("""
                import hashlib, hmac, time, uuid, requests

                app_key = "YOUR_APP_KEY"
                app_secret = "YOUR_APP_SECRET"
                ts = str(int(time.time()))
                nonce = str(uuid.uuid4())
                path = "%s"
                query = "page=1&pageSize=20"
                body_hash = hashlib.sha256(b"").hexdigest()
                canonical = f"%s\\n{path}\\n{query}\\n{body_hash}\\n{ts}\\n{nonce}"
                sig = hmac.new(app_secret.encode(), canonical.encode(), hashlib.sha256).hexdigest()

                resp = requests.request("%s", f"%s?{query}", headers={
                    "X-App-Key": app_key, "X-Timestamp": ts, "X-Nonce": nonce, "X-Signature": sig
                })
                print(resp.json())
                """, fullPath, api.getHttpMethod(), api.getHttpMethod(), fullUrl);

        String javaSnippet = String.format("""
                // Using Data API HmacAuthUtil (HMAC-SHA256)
                long ts = Instant.now().getEpochSecond();
                String nonce = UUID.randomUUID().toString();
                String payload = HmacAuthUtil.canonicalPayload("%s", "%s", Map.of("page", "1", "pageSize", "20"), null, ts, nonce);
                String sig = HmacAuthUtil.sign(appSecret, payload);
                // Attach headers: X-App-Key, X-Timestamp, X-Nonce, X-Signature -> %s
                """, api.getHttpMethod(), fullPath, fullUrl);

        return ApiDocBundle.builder()
                .apiVersionId(ver.getId())
                .fullPath(fullPath)
                .httpMethod(api.getHttpMethod())
                .openApiJson(openApiJson)
                .codeSnippets(Map.of("curl", curlSnippet, "python", pythonSnippet, "java", javaSnippet))
                .build();
    }
}
