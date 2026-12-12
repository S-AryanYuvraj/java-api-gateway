package com.aryan.gateway.ratelimit;

import java.util.function.LongSupplier;

/**
 * Classic token bucket, pure Java with no framework dependencies so it can be
 * compiled and tested with plain javac.
 *
 * Tokens refill continuously at {@code refillPerSecond} up to {@code capacity}.
 * Capacity is the burst size; refill rate is the sustained rate. Refill is
 * lazy: computed from elapsed time on each acquire, no background thread.
 *
 * Thread safety: all state access is synchronized on this bucket. One bucket
 * per key, so contention is only between requests from the same caller.
 */
public final class TokenBucket {

    private final long capacity;
    private final double refillPerSecond;
    private final LongSupplier clockMillis;

    private double tokens;
    private long lastRefillMillis;

    public TokenBucket(long capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::currentTimeMillis);
    }

    public TokenBucket(long capacity, double refillPerSecond, LongSupplier clockMillis) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (refillPerSecond <= 0) {
            throw new IllegalArgumentException("refillPerSecond must be > 0");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clockMillis = clockMillis;
        this.tokens = capacity; // new callers start with a full bucket
        this.lastRefillMillis = clockMillis.getAsLong();
    }

    public synchronized RateLimitResult tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return new RateLimitResult(true, (long) tokens, capacity, 0);
        }
        double deficit = 1.0 - tokens;
        long retryAfter = Math.max(1L, (long) Math.ceil(deficit / refillPerSecond));
        return new RateLimitResult(false, 0, capacity, retryAfter);
    }

    private void refill() {
        long now = clockMillis.getAsLong();
        long elapsedMillis = now - lastRefillMillis;
        if (elapsedMillis <= 0) {
            return;
        }
        tokens = Math.min(capacity, tokens + elapsedMillis / 1000.0 * refillPerSecond);
        lastRefillMillis = now;
    }
}
