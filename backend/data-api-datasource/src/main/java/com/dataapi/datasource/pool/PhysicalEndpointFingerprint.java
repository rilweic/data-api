package com.dataapi.datasource.pool;

import com.dataapi.datasource.model.DatasourceModels.EndpointConfig;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Normalizes target MySQL/ES endpoints into a canonical Physical Endpoint fingerprint
 * so multiple Workspaces pointing to the same physical store share one concurrency ceiling (ADR-0007).
 */
public final class PhysicalEndpointFingerprint {

    private PhysicalEndpointFingerprint() {
    }

    public static String compute(String type, EndpointConfig config) {
        if ("MYSQL".equalsIgnoreCase(type)) {
            String host = config.getHost().trim().toLowerCase(Locale.ROOT);
            int port = config.getPort() != null ? config.getPort() : 3306;
            return "mysql://" + host + ":" + port;
        }
        if ("ELASTICSEARCH".equalsIgnoreCase(type)) {
            if (config.getClusterUuid() != null && !config.getClusterUuid().isBlank()) {
                return "es://" + config.getClusterUuid().trim();
            }
            List<String> normalized = config.getNodes().stream()
                    .map(n -> {
                        String s = n.contains("://") ? n : "http://" + n;
                        URI u = URI.create(s);
                        int port = u.getPort() > 0 ? u.getPort() : 9200;
                        return u.getHost().toLowerCase(Locale.ROOT) + ":" + port;
                    })
                    .sorted(Comparator.naturalOrder())
                    .toList();
            return "es://" + String.join(",", normalized);
        }
        throw new IllegalArgumentException("Unsupported datasource type: " + type);
    }
}
