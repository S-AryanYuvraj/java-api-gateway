package com.aryan.gateway.config;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All gateway config from application.yml under {@code gateway.*}.
 * Example:
 * <pre>
 * gateway:
 *   rate-limit:
 *     store: memory        # memory | redis
 *     capacity: 20         # burst size per identity
 *     refill-per-second: 5 # sustained rate per identity
 *     ip-capacity-multiplier: 10  # per-IP ceiling = capacity x this
 *   trust-forwarded-for: false    # true only behind a trusted reverse proxy
 *   routes:
 *     - path-prefix: /gateway/users
 *       upstream: http://localhost:9001
 * </pre>
 *
 * Invalid values fail startup with a clear message instead of being silently
 * replaced: a typo in the store or a route should never quietly change the
 * limiting or proxying behaviour. A value of 0 for a numeric limit means
 * "not set" and falls back to the default shown in application.yml.
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(RateLimit rateLimit, List<Route> routes,
                                boolean trustForwardedFor) {

    public record RateLimit(String store, long capacity, double refillPerSecond,
                            long ipCapacityMultiplier) {
        public RateLimit {
            if (store == null || store.isBlank()) {
                store = "memory";
            }
            store = store.trim().toLowerCase();
            if (capacity == 0) {
                capacity = 20;
            }
            if (capacity < 1 || capacity > 10_000_000) {
                throw new IllegalArgumentException(
                        "gateway.rate-limit.capacity must be between 1 and 10000000");
            }
            if (refillPerSecond == 0) {
                refillPerSecond = 5;
            }
            if (!Double.isFinite(refillPerSecond) || refillPerSecond <= 0
                    || refillPerSecond > 10_000_000) {
                throw new IllegalArgumentException(
                        "gateway.rate-limit.refill-per-second must be a positive finite number");
            }
            if (ipCapacityMultiplier == 0) {
                ipCapacityMultiplier = 10;
            }
            if (ipCapacityMultiplier < 1 || ipCapacityMultiplier > 1000) {
                throw new IllegalArgumentException(
                        "gateway.rate-limit.ip-capacity-multiplier must be between 1 and 1000");
            }
        }
    }

    /** Requests to {@code pathPrefix}/** are proxied to {@code upstream} + the rest of the path. */
    public record Route(String pathPrefix, String upstream) {
    }

    public GatewayProperties {
        if (rateLimit == null) {
            rateLimit = new RateLimit("memory", 20, 5, 10);
        }
        if (routes == null) {
            routes = List.of();
        }
        Set<String> seenPrefixes = new HashSet<>();
        routes = routes.stream().map(route -> validateRoute(route, seenPrefixes)).toList();
    }

    /**
     * Routes are operator config, never caller input, but validate them at
     * startup anyway: a malformed upstream should fail fast here, not turn
     * into a 500 (or a request to an unintended host) at proxy time.
     */
    private static Route validateRoute(Route route, Set<String> seenPrefixes) {
        if (route == null || route.pathPrefix() == null || route.upstream() == null) {
            throw new IllegalArgumentException("gateway.routes entries need path-prefix and upstream");
        }
        String prefix = route.pathPrefix().trim();
        if (!prefix.startsWith("/") || prefix.equals("/") || prefix.endsWith("/")
                || prefix.contains(" ") || prefix.contains("..") || prefix.contains("?")
                || prefix.contains("#") || prefix.contains("\\")) {
            throw new IllegalArgumentException(
                    "gateway route path-prefix must look like /gateway/users, got: " + prefix);
        }
        if (!seenPrefixes.add(prefix)) {
            throw new IllegalArgumentException("duplicate gateway route path-prefix: " + prefix);
        }
        String upstream = route.upstream().trim();
        while (upstream.endsWith("/")) {
            upstream = upstream.substring(0, upstream.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(upstream);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("gateway route upstream is not a valid URI: " + upstream, e);
        }
        boolean schemeOk = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        if (!schemeOk || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "gateway route upstream must be http(s)://host[:port][/path] with no "
                            + "credentials, query, or fragment, got: " + upstream);
        }
        return new Route(prefix, upstream);
    }
}
