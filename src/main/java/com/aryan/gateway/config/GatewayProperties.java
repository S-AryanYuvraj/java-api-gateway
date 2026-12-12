package com.aryan.gateway.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All gateway config from application.yml under {@code gateway.*}.
 * Example:
 * <pre>
 * gateway:
 *   rate-limit:
 *     store: memory        # memory | redis
 *     capacity: 20         # burst size per key
 *     refill-per-second: 5 # sustained rate per key
 *   routes:
 *     - path-prefix: /gateway/users
 *       upstream: http://localhost:9001
 * </pre>
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(RateLimit rateLimit, List<Route> routes) {

    public record RateLimit(String store, long capacity, double refillPerSecond) {
        public RateLimit {
            if (store == null || store.isBlank()) {
                store = "memory";
            }
            if (capacity < 1) {
                capacity = 20;
            }
            if (refillPerSecond <= 0) {
                refillPerSecond = 5;
            }
        }
    }

    /** Requests to {@code pathPrefix}/** are proxied to {@code upstream} + the rest of the path. */
    public record Route(String pathPrefix, String upstream) {
    }

    public GatewayProperties {
        if (rateLimit == null) {
            rateLimit = new RateLimit("memory", 20, 5);
        }
        if (routes == null) {
            routes = List.of();
        }
    }
}
