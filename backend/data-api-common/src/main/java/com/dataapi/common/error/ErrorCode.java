package com.dataapi.common.error;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * Standardized platform and Data Plane error codes mapped to HTTP status codes.
 */
@Getter
public enum ErrorCode {

    SUCCESS("0", HttpStatus.OK, "ok"),

    // 400 Bad Request
    PARAM_INVALID("PARAM_INVALID", HttpStatus.BAD_REQUEST, "Invalid request parameter"),
    PAGINATION_DEPTH_EXCEEDED("PAGINATION_DEPTH_EXCEEDED", HttpStatus.BAD_REQUEST, "Pagination depth exceeds guardrail limit"),
    DATASET_NOT_ALLOWED("DATASET_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "Target dataset is outside datasource whitelist"),
    SQL_SECURITY_VIOLATION("SQL_SECURITY_VIOLATION", HttpStatus.BAD_REQUEST, "Query violates read-only AST security policy"),
    DSL_SECURITY_VIOLATION("DSL_SECURITY_VIOLATION", HttpStatus.BAD_REQUEST, "Elasticsearch DSL violates security policy"),
    IMMUTABLE_CONTRACT_VIOLATION("IMMUTABLE_CONTRACT_VIOLATION", HttpStatus.BAD_REQUEST, "Cannot mutate frozen published contract"),

    // 401 Unauthorized
    AUTH_REQUIRED("AUTH_REQUIRED", HttpStatus.UNAUTHORIZED, "Authentication required"),
    AUTH_SIGNATURE_INVALID("AUTH_SIGNATURE_INVALID", HttpStatus.UNAUTHORIZED, "Invalid HMAC signature"),
    AUTH_TOKEN_EXPIRED("AUTH_TOKEN_EXPIRED", HttpStatus.UNAUTHORIZED, "Bearer token expired or invalid"),
    AUTH_TOKEN_INVALID("AUTH_TOKEN_INVALID", HttpStatus.UNAUTHORIZED, "Bearer token is invalid"),
    AUTH_CREDENTIAL_REVOKED("AUTH_CREDENTIAL_REVOKED", HttpStatus.UNAUTHORIZED, "App credential revoked or expired"),
    AUTH_REPLAY_DETECTED("AUTH_REPLAY_DETECTED", HttpStatus.UNAUTHORIZED, "Replay attack detected"),

    // 403 Forbidden
    FORBIDDEN("FORBIDDEN", HttpStatus.FORBIDDEN, "Permission denied"),
    SUBSCRIPTION_VERSION_NOT_GRANTED("SUBSCRIPTION_VERSION_NOT_GRANTED", HttpStatus.FORBIDDEN, "Consumer app is not subscribed to this API version"),
    APP_SUSPENDED("APP_SUSPENDED", HttpStatus.FORBIDDEN, "Consumer app is suspended"),

    // 404 Not Found
    RESOURCE_NOT_FOUND("RESOURCE_NOT_FOUND", HttpStatus.NOT_FOUND, "Resource not found"),
    API_NOT_FOUND("API_NOT_FOUND", HttpStatus.NOT_FOUND, "Data API version not found or not published"),

    // 429 Too Many Requests
    RATE_LIMIT_EXCEEDED("RATE_LIMIT_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded"),
    QUOTA_EXCEEDED("QUOTA_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS, "Subscription quota exceeded"),

    // 503 Service Unavailable
    DS_CIRCUIT_OPEN("DS_CIRCUIT_OPEN", HttpStatus.SERVICE_UNAVAILABLE, "Datasource circuit breaker is open"),
    API_CIRCUIT_OPEN("API_CIRCUIT_OPEN", HttpStatus.SERVICE_UNAVAILABLE, "Data API circuit breaker is open"),
    CONCURRENCY_BUDGET_EXHAUSTED("CONCURRENCY_BUDGET_EXHAUSTED", HttpStatus.SERVICE_UNAVAILABLE, "Physical endpoint concurrency budget exhausted"),
    CONCURRENCY_LEASE_UNAVAILABLE("CONCURRENCY_LEASE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE, "Cannot acquire global concurrency lease while Redis is unavailable"),
    ENDPOINT_DRAINING("ENDPOINT_DRAINING", HttpStatus.SERVICE_UNAVAILABLE, "Physical endpoint is draining after recovery"),
    SNAPSHOT_LEASE_EXPIRED("SNAPSHOT_LEASE_EXPIRED", HttpStatus.SERVICE_UNAVAILABLE, "Data plane metadata snapshot lease expired"),
    REDIS_STRICT_GUARD_UNAVAILABLE("REDIS_STRICT_GUARD_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE, "Strict security/quota guard unavailable due to Redis outage"),
    DATASOURCE_UNAVAILABLE("DATASOURCE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE, "Target datasource is unavailable"),

    // 504 Gateway Timeout
    QUERY_TIMEOUT("QUERY_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, "Underlying query execution timed out"),

    // 500 Internal Server Error
    INTERNAL_ERROR("INTERNAL_ERROR", HttpStatus.INTERNAL_SERVER_ERROR, "Internal platform error");

    private final String code;
    private final HttpStatus httpStatus;
    private final String defaultMessage;

    ErrorCode(String code, HttpStatus httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }
}
