package com.aryan.gateway.web;

import com.aryan.gateway.config.GatewayProperties;
import com.aryan.gateway.ratelimit.RateLimitResult;
import com.aryan.gateway.ratelimit.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies rate limiting to every request except /health (health checks must
 * never be throttled, or an orchestrator could kill a healthy instance
 * during a traffic spike).
 *
 * Two buckets are checked per request:
 *   1. a per-IP ceiling bucket (capacity x ip-capacity-multiplier), and
 *   2. a per-identity bucket keyed by X-Api-Key, else X-User-Id, else IP.
 * Identity headers are bucket keys, not validated credentials -- anyone can
 * invent a new X-Api-Key -- so the IP ceiling is what bounds key rotation
 * from one source. When the identity already is the IP, only one bucket is
 * charged. A request rejected by the identity bucket has still spent an IP
 * token; that is deliberate, since rejected traffic is still traffic.
 *
 * Identity values are SHA-256 hashed before use as bucket keys, so raw API
 * keys are never stored in the in-memory map or in Redis, and key length is
 * bounded no matter what a caller sends. Over-long identity headers are
 * ignored and the caller falls back to the IP bucket.
 *
 * Client IP is the connection's remote address. X-Forwarded-For is honoured
 * only when gateway.trust-forwarded-for=true, which must only be set when
 * the gateway is reachable exclusively through a trusted reverse proxy that
 * overwrites the header (see deploy/nginx.conf.example); otherwise any
 * caller could spoof it and dodge the IP ceiling. The last entry is used,
 * matching a proxy that appends the real client address.
 *
 * Allowed:  X-RateLimit-Limit / X-RateLimit-Remaining headers, request proceeds.
 * Rejected: 429 with Retry-After (seconds) and a small JSON body.
 * Limiter store unavailable (e.g. Redis down): 503, fail-closed.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final int MAX_IDENTITY_HEADER_LENGTH = 512;

    private final RateLimiter rateLimiter;
    private final RateLimiter ipRateLimiter;
    private final boolean trustForwardedFor;

    public RateLimitFilter(@Qualifier("rateLimiter") RateLimiter rateLimiter,
                           @Qualifier("ipRateLimiter") RateLimiter ipRateLimiter,
                           GatewayProperties props) {
        this.rateLimiter = rateLimiter;
        this.ipRateLimiter = ipRateLimiter;
        this.trustForwardedFor = props.trustForwardedFor();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "/health".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        RateLimitResult result;
        try {
            String identityKey = callerKey(request, trustForwardedFor);
            if (!identityKey.startsWith("ip:")) {
                RateLimitResult ipResult = ipRateLimiter.tryAcquire(
                        "ipceil:" + hash(clientIp(request, trustForwardedFor)));
                if (!ipResult.allowed()) {
                    reject(response, ipResult);
                    return;
                }
            }
            result = rateLimiter.tryAcquire(identityKey);
        } catch (RuntimeException e) {
            // Fail closed with a clean 503 instead of a stack-trace 500 or,
            // worse, silently letting traffic through unlimited.
            log.warn("rate limiter unavailable, rejecting request: {}", e.toString());
            response.setStatus(503);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"rate_limiter_unavailable\"}");
            return;
        }

        if (!result.allowed()) {
            reject(response, result);
            return;
        }
        response.setHeader("X-RateLimit-Limit", String.valueOf(result.capacity()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remainingTokens()));
        chain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, RateLimitResult result) throws IOException {
        log.debug("rate limited request, retry after {}s", result.retryAfterSeconds());
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
        response.setHeader("X-RateLimit-Limit", String.valueOf(result.capacity()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remainingTokens()));
        response.setContentType("application/json");
        response.getWriter().write(
                "{\"error\":\"rate_limited\",\"retryAfterSeconds\":"
                        + result.retryAfterSeconds() + "}");
    }

    static String callerKey(HttpServletRequest request, boolean trustForwardedFor) {
        String apiKey = usableHeader(request.getHeader("X-Api-Key"));
        if (apiKey != null) {
            return "key:" + hash(apiKey);
        }
        String userId = usableHeader(request.getHeader("X-User-Id"));
        if (userId != null) {
            return "user:" + hash(userId);
        }
        return "ip:" + hash(clientIp(request, trustForwardedFor));
    }

    static String clientIp(HttpServletRequest request, boolean trustForwardedFor) {
        if (trustForwardedFor) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                String[] parts = forwardedFor.split(",");
                String last = parts[parts.length - 1].trim();
                if (looksLikeIp(last)) {
                    return last;
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    private static String usableHeader(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_IDENTITY_HEADER_LENGTH) {
            return null;
        }
        return value;
    }

    private static boolean looksLikeIp(String value) {
        if (value.length() < 2 || value.length() > 45) {
            return false;
        }
        boolean hasDigit = false;
        for (char c : value.toCharArray()) {
            if (Character.isDigit(c)) {
                hasDigit = true;
            } else if (!(c == '.' || c == ':' || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return hasDigit;
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
