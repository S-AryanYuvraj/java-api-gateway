package com.aryan.gateway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aryan.gateway.config.GatewayProperties;
import com.aryan.gateway.ratelimit.InMemoryRateLimiter;
import com.aryan.gateway.ratelimit.RateLimiter;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {

    private static GatewayProperties props(boolean trustForwardedFor) {
        return new GatewayProperties(
                new GatewayProperties.RateLimit("memory", 2, 0.001, 2), List.of(),
                trustForwardedFor);
    }

    private static MockHttpServletRequest request(String apiKey) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/demo");
        request.setRemoteAddr("203.0.113.7");
        if (apiKey != null) {
            request.addHeader("X-Api-Key", apiKey);
        }
        return request;
    }

    @Test
    void identityKeysAreHashedAndBounded() {
        String key = RateLimitFilter.callerKey(request("super-secret-value"), false);
        assertTrue(key.startsWith("key:"));
        assertFalse(key.contains("super-secret-value"), "raw API key must not be stored");
        assertEquals(4 + 64, key.length()); // prefix + SHA-256 hex

        // Over-long identity headers are ignored; caller falls back to IP.
        String longKey = RateLimitFilter.callerKey(request("x".repeat(600)), false);
        assertTrue(longKey.startsWith("ip:"));
    }

    @Test
    void forwardedForOnlyHonouredWhenTrusted() {
        MockHttpServletRequest request = request(null);
        request.addHeader("X-Forwarded-For", "198.51.100.9");
        assertEquals("203.0.113.7", RateLimitFilter.clientIp(request, false),
                "untrusted X-Forwarded-For must be ignored (spoofable)");
        assertEquals("198.51.100.9", RateLimitFilter.clientIp(request, true));

        // With an appending proxy the last entry is the real client; earlier
        // client-supplied entries must not win.
        MockHttpServletRequest appended = request(null);
        appended.addHeader("X-Forwarded-For", "10.0.0.1, 198.51.100.9");
        assertEquals("198.51.100.9", RateLimitFilter.clientIp(appended, true));

        MockHttpServletRequest garbage = request(null);
        garbage.addHeader("X-Forwarded-For", "not-an-ip");
        assertEquals("203.0.113.7", RateLimitFilter.clientIp(garbage, true));
    }

    @Test
    void keyRotationHitsIpCeiling() throws Exception {
        // Identity capacity 2, IP ceiling 2 x 2 = 4.
        RateLimitFilter filter = new RateLimitFilter(
                new InMemoryRateLimiter(2, 0.001),
                new InMemoryRateLimiter(4, 0.002),
                props(false));
        for (int i = 0; i < 4; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean proceeded = new AtomicBoolean();
            filter.doFilterInternal(request("rotated-" + i), response,
                    (req, res) -> proceeded.set(true));
            assertTrue(proceeded.get(), "request " + i + " should pass");
        }
        MockHttpServletResponse fifth = new MockHttpServletResponse();
        AtomicBoolean proceeded = new AtomicBoolean();
        filter.doFilterInternal(request("rotated-5"), fifth,
                (req, res) -> proceeded.set(true));
        assertFalse(proceeded.get());
        assertEquals(429, fifth.getStatus());
        assertTrue(fifth.getHeader("Retry-After") != null);
    }

    @Test
    void limiterFailureIs503FailClosed() throws Exception {
        RateLimiter broken = key -> {
            throw new IllegalStateException("store down");
        };
        RateLimitFilter filter = new RateLimitFilter(broken, broken, props(false));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean proceeded = new AtomicBoolean();
        filter.doFilterInternal(request("any-key"), response,
                (req, res) -> proceeded.set(true));
        assertFalse(proceeded.get(), "must not let traffic through unlimited");
        assertEquals(503, response.getStatus());
        assertTrue(response.getContentAsString().contains("rate_limiter_unavailable"));
    }
}
