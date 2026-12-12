package com.aryan.gateway.web;

import com.aryan.gateway.config.GatewayProperties;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Liveness endpoint. Exempt from rate limiting (see RateLimitFilter). */
@RestController
public class HealthController {

    private final GatewayProperties props;

    public HealthController(GatewayProperties props) {
        this.props = props;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "rateLimitStore", props.rateLimit().store(),
                "routes", props.routes().size());
    }

    /** Demo endpoint so the gateway and limiter can be exercised with no upstream running. */
    @GetMapping("/api/demo")
    public Map<String, String> demo() {
        return Map.of("message", "hello from behind the gateway");
    }
}
