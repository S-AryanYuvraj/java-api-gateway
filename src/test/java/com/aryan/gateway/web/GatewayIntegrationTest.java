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

/** Tiny bucket (capacity 3, near-zero refill) so the 429 path is deterministic. */
@SpringBootTest(properties = {
        "gateway.rate-limit.store=memory",
        "gateway.rate-limit.capacity=3",
        "gateway.rate-limit.refill-per-second=0.001",
        "gateway.routes[0].path-prefix=/gateway/dead",
        "gateway.routes[0].upstream=http://127.0.0.1:1"
})
@AutoConfigureMockMvc
class GatewayIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void healthIsUpAndNotRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            mvc.perform(get("/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));
        }
    }

    @Test
    void exhaustingBucketReturns429WithRetryAfter() throws Exception {
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-429"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"));
        }
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-429"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(content().json("{\"error\":\"rate_limited\"}", false));
    }

    @Test
    void differentApiKeysHaveSeparateBuckets() throws Exception {
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-a"))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-a"))
                .andExpect(status().isTooManyRequests());
        mvc.perform(get("/api/demo").header("X-Api-Key", "test-key-b"))
                .andExpect(status().isOk());
    }

    @Test
    void unknownGatewayRouteIs404() throws Exception {
        mvc.perform(get("/gateway/unknown/1").header("X-Api-Key", "test-key-route"))
                .andExpect(status().isNotFound());
    }

    @Test
    void deadUpstreamIs502() throws Exception {
        mvc.perform(get("/gateway/dead/1").header("X-Api-Key", "test-key-dead"))
                .andExpect(status().isBadGateway());
    }
}
