package com.dataapi.common.error;

/**
 * Marker exception exclusively for underlying datasource infrastructure/connectivity faults
 * (pool exhaustion, TCP connect/reset, ES 502/503/429).
 * Recorded by the outer Datasource CircuitBreaker and explicitly ignored by the inner Data API CircuitBreaker (ADR-0007).
 */
public class DatasourceConnectivityException extends RuntimeException {

    public DatasourceConnectivityException(String message, Throwable cause) {
        super(message, cause);
    }

    public DatasourceConnectivityException(String message) {
        super(message);
    }
}
