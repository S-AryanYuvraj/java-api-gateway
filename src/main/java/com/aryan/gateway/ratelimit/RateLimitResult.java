package com.aryan.gateway.ratelimit;

/**
 * Outcome of one rate-limit check.
 *
 * @param allowed           whether the request may proceed
 * @param remainingTokens   whole tokens left in the bucket after this check
 * @param capacity          bucket capacity (burst size), for X-RateLimit-Limit
 * @param retryAfterSeconds seconds until at least one token is available; 0 if allowed
 */
public record RateLimitResult(boolean allowed, long remainingTokens, long capacity,
                              long retryAfterSeconds) {
}
