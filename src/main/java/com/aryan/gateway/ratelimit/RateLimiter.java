package com.aryan.gateway.ratelimit;

/**
 * Per-key rate limiter. The key is the caller's identity: an API key if
 * present, else a user id, else the client IP (see RateLimitFilter).
 *
 * Implementations: InMemoryRateLimiter (single instance, default) and
 * RedisRateLimiter (shared across instances, opt-in via config).
 */
public interface RateLimiter {

    /** Try to consume one token for {@code key}. Never blocks. */
    RateLimitResult tryAcquire(String key);
}
