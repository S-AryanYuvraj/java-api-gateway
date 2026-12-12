package com.aryan.gateway.web;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Liveness endpoint, exempt from rate limiting (see RateLimitFilter).
 * Deliberately returns status only: store type and route counts are
 * deployment details that unauthenticated callers do not need.
 */
@RestController
public class HealthController {

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    /** Demo endpoint so the gateway and limiter can be exercised with no upstream running. */
    @GetMapping("/api/demo")
    public Map<String, String> demo() {
        return Map.of("message", "hello from behind the gateway");
    }
}
