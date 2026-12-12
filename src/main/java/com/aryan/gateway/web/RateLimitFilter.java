package com.aryan.gateway.web;

import com.aryan.gateway.ratelimit.RateLimitResult;
import com.aryan.gateway.ratelimit.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies the rate limit to every request except /health (health checks must
 * never be throttled, or a load balancer would kill a healthy instance).
 *
 * Caller identity, in order: X-Api-Key header, then X-User-Id header, then
 * client IP. In a real deployment the API key would be validated against a
 * store first; here it is the bucket key, which is the part being proven.
 *
 * Allowed:  X-RateLimit-Limit / X-RateLimit-Remaining headers, request proceeds.
 * Rejected: 429 with Retry-After (seconds) and a small JSON body.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter rateLimiter;

    public RateLimitFilter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "/health".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        RateLimitResult result = rateLimiter.tryAcquire(callerKey(request));
        response.setHeader("X-RateLimit-Limit", String.valueOf(result.capacity()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remainingTokens()));

        if (!result.allowed()) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"error\":\"rate_limited\",\"retryAfterSeconds\":"
                            + result.retryAfterSeconds() + "}");
            return;
        }
        chain.doFilter(request, response);
    }

    static String callerKey(HttpServletRequest request) {
        String apiKey = request.getHeader("X-Api-Key");
        if (apiKey != null && !apiKey.isBlank()) {
            return "key:" + apiKey;
        }
        String userId = request.getHeader("X-User-Id");
        if (userId != null && !userId.isBlank()) {
            return "user:" + userId;
        }
        return "ip:" + request.getRemoteAddr();
    }
}
