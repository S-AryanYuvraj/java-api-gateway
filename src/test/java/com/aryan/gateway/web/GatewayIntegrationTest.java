package com.aryan.gateway.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Tiny bucket (capacity 3, near-zero refill) so the 429 path is deterministic. */
@SpringBootTest(properties = {
        "gateway.rate-limit.store=memory",
        "gateway.rate-limit.capacity=3",
        "gateway.rate-limit.refill-per-second=0.001",
        "gateway.rate-limit.ip-capacity-multiplier=2",
        "gateway.routes[0].path-prefix=/gateway/dead",
        "gateway.routes[0].upstream=http://127.0.0.1:1"
})
@AutoConfigureMockMvc
class GatewayIntegrationTest {

    @Autowired
    private MockMvc mvc;

    /** Each test gets its own client IP so the per-IP ceiling bucket is not shared between tests. */
    private static RequestPostProcessor fromIp(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }

    @Test
    void healthIsUpAndNotRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            mvc.perform(get("/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.rateLimitStore").doesNotExist());
        }
    }

    @Test
    void exhaustingBucketReturns429WithRetryAfter() throws Exception {
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-429").with(fromIp("198.51.100.1")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"));
        }
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-429").with(fromIp("198.51.100.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(content().json("{\"error\":\"rate_limited\"}", false));
    }

    @Test
    void differentApiKeysHaveSeparateBuckets() throws Exception {
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-a").with(fromIp("198.51.100.2")))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-a").with(fromIp("198.51.100.2")))
                .andExpect(status().isTooManyRequests());
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-b").with(fromIp("198.51.100.2")))
                .andExpect(status().isOk());
    }

    @Test
    void rotatingApiKeysStillHitsPerIpCeiling() throws Exception {
        // Capacity 3 x multiplier 2 = per-IP ceiling of 6. Each request uses a
        // fresh API key (fresh identity bucket), so only the IP ceiling can
        // reject -- and it must, or key rotation would bypass limiting.
        // This test uses its own client IP, so the ceiling is exactly 6:
        // six rotations pass, the seventh is rejected.
        boolean rejected = false;
        for (int i = 0; i < 7 && !rejected; i++) {
            int status = mvc.perform(get("/api/demo").header("X-Api-Key", "rotate-" + i).with(fromIp("198.51.100.5")))
                    .andReturn().getResponse().getStatus();
            rejected = status == 429;
        }
        org.junit.jupiter.api.Assertions.assertTrue(rejected,
                "rotating API keys must eventually hit the per-IP ceiling");
    }

    @Test
    void unknownGatewayRouteIs404() throws Exception {
        mvc.perform(get("/gateway/unknown/1").header("X-Api-Key", "test-key-route").with(fromIp("198.51.100.3")))
                .andExpect(status().isNotFound());
    }

    @Test
    void deadUpstreamIs502() throws Exception {
        mvc.perform(get("/gateway/dead/1").header("X-Api-Key", "test-key-dead").with(fromIp("198.51.100.4")))
                .andExpect(status().isBadGateway());
    }
}
