package com.aryan.gateway.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class GatewayPropertiesTest {

    private static GatewayProperties.RateLimit limits(String store) {
        return new GatewayProperties.RateLimit(store, 20, 5, 10);
    }

    @Test
    void validRouteIsNormalized() {
        GatewayProperties props = new GatewayProperties(limits("memory"),
                List.of(new GatewayProperties.Route("/gateway/users", "http://localhost:9001/")),
                false);
        assertEquals("http://localhost:9001", props.routes().get(0).upstream());
    }

    @Test
    void dangerousOrMalformedUpstreamsFailFast() {
        for (String upstream : List.of(
                "file:///etc/passwd",
                "http://user:pass@localhost:9001",
                "http://localhost:9001?x=1",
                "not a uri",
                "localhost:9001")) {
            assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                    limits("memory"),
                    List.of(new GatewayProperties.Route("/gateway/x", upstream)), false),
                    "upstream should be rejected: " + upstream);
        }
    }

    @Test
    void malformedPrefixesAndDuplicatesFailFast() {
        for (String prefix : List.of("gateway/x", "/", "/gateway/x/", "/gateway/../x")) {
            assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                    limits("memory"),
                    List.of(new GatewayProperties.Route(prefix, "http://localhost:9001")), false),
                    "prefix should be rejected: " + prefix);
        }
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                limits("memory"),
                List.of(new GatewayProperties.Route("/gateway/x", "http://localhost:9001"),
                        new GatewayProperties.Route("/gateway/x", "http://localhost:9002")),
                false));
    }

    @Test
    void invalidLimitsFailFast() {
        assertThrows(IllegalArgumentException.class,
                () -> new GatewayProperties.RateLimit("memory", -1, 5, 10));
        assertThrows(IllegalArgumentException.class,
                () -> new GatewayProperties.RateLimit("memory", 20, Double.NaN, 10));
        assertThrows(IllegalArgumentException.class,
                () -> new GatewayProperties.RateLimit("memory", 20, 5, -1));
    }

    @Test
    void unknownStoreFailsFastInsteadOfSilentlyUsingMemory() {
        GatewayProperties props = new GatewayProperties(limits("redsi"), List.of(), false);
        AppConfig config = new AppConfig();
        assertThrows(IllegalStateException.class, () -> config.rateLimiter(props, null));
    }
}
