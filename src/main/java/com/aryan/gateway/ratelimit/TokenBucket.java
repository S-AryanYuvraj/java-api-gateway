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
    private long lastAccessMillis;
    private boolean evicted;

    public TokenBucket(long capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::currentTimeMillis);
    }

    public TokenBucket(long capacity, double refillPerSecond, LongSupplier clockMillis) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (!Double.isFinite(refillPerSecond) || refillPerSecond <= 0) {
            throw new IllegalArgumentException("refillPerSecond must be a positive finite number");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clockMillis = clockMillis;
        this.tokens = capacity; // new callers start with a full bucket
        this.lastRefillMillis = clockMillis.getAsLong();
        this.lastAccessMillis = lastRefillMillis;
    }

    public synchronized RateLimitResult tryAcquire() {
        lastAccessMillis = clockMillis.getAsLong();
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return new RateLimitResult(true, (long) tokens, capacity, 0);
        }
        double deficit = 1.0 - tokens;
        long retryAfter = Math.max(1L, (long) Math.ceil(deficit / refillPerSecond));
        return new RateLimitResult(false, 0, capacity, retryAfter);
    }

    /**
     * Like {@link #tryAcquire()} but returns null if this bucket has been
     * evicted from its limiter's map, so the limiter can retry against the
     * live bucket instead of spending a token on an orphaned one.
     */
    synchronized RateLimitResult tryAcquireIfLive() {
        if (evicted) {
            return null;
        }
        return tryAcquire();
    }

    /**
     * Marks this bucket evicted if it has been idle since {@code cutoffMillis}
     * (last access at or before the cutoff). The limiter only evicts buckets
     * idle longer than the full-refill time, which are indistinguishable from
     * fresh buckets, so eviction never changes a caller's limit.
     */
    synchronized boolean markEvictedIfIdle(long cutoffMillis) {
        if (!evicted && lastAccessMillis <= cutoffMillis) {
            evicted = true;
            return true;
        }
        return false;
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
