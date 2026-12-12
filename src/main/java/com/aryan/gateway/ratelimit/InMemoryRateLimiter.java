package com.aryan.gateway.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Single-instance rate limiter: one TokenBucket per key in a ConcurrentHashMap.
 *
 * Correct for one gateway process. With multiple instances each process keeps
 * its own buckets, so the effective limit multiplies by instance count -- that
 * is exactly when to switch to RedisRateLimiter (same interface, config flag).
 *
 * Known limitation, stated plainly: buckets are never evicted, so a flood of
 * distinct keys grows the map. Production fix: evict buckets idle longer than
 * the full-refill time (capacity / refillPerSecond seconds), since an idle
 * full bucket is identical to a fresh one. Not implemented yet; see docs/architecture-decisions.md.
 */
public final class InMemoryRateLimiter implements RateLimiter {

    private final long capacity;
    private final double refillPerSecond;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public InMemoryRateLimiter(long capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::currentTimeMillis);
    }

    public InMemoryRateLimiter(long capacity, double refillPerSecond, LongSupplier clockMillis) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clockMillis = clockMillis;
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        TokenBucket bucket = buckets.computeIfAbsent(key,
                k -> new TokenBucket(capacity, refillPerSecond, clockMillis));
        return bucket.tryAcquire();
    }

    /** Visible for tests/monitoring: how many distinct keys have buckets. */
    public int bucketCount() {
        return buckets.size();
    }
}
