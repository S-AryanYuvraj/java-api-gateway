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
 * Memory bound: when the map grows past a threshold, buckets idle longer than
 * the full-refill time (capacity / refillPerSecond seconds) are evicted. An
 * idle bucket that long has refilled to full, so it is identical to a fresh
 * bucket and evicting it does not change any caller's limit. A flood of
 * distinct keys that are all still active can still grow the map between
 * sweeps; the per-IP ceiling in the web filter bounds how fast one source
 * can create new identity buckets.
 */
public final class InMemoryRateLimiter implements RateLimiter {

    static final int DEFAULT_SWEEP_THRESHOLD = 10_000;

    private final long capacity;
    private final double refillPerSecond;
    private final LongSupplier clockMillis;
    private final int sweepThreshold;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public InMemoryRateLimiter(long capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::currentTimeMillis);
    }

    public InMemoryRateLimiter(long capacity, double refillPerSecond, LongSupplier clockMillis) {
        this(capacity, refillPerSecond, clockMillis, DEFAULT_SWEEP_THRESHOLD);
    }

    public InMemoryRateLimiter(long capacity, double refillPerSecond, LongSupplier clockMillis,
                               int sweepThreshold) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clockMillis = clockMillis;
        this.sweepThreshold = sweepThreshold;
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        while (true) {
            boolean isNewKey = !buckets.containsKey(key);
            TokenBucket bucket = buckets.computeIfAbsent(key,
                    k -> new TokenBucket(capacity, refillPerSecond, clockMillis));
            RateLimitResult result = bucket.tryAcquireIfLive();
            if (result == null) {
                // Evicted concurrently; drop the orphan and retry on the live bucket.
                buckets.remove(key, bucket);
                continue;
            }
            if (isNewKey && buckets.size() > sweepThreshold) {
                evictIdleBuckets();
            }
            return result;
        }
    }

    private void evictIdleBuckets() {
        double fullRefillMillis = capacity / refillPerSecond * 1000.0;
        if (fullRefillMillis > Long.MAX_VALUE / 2.0) {
            return; // refill so slow that no bucket can be idle long enough yet
        }
        long cutoff = clockMillis.getAsLong() - (long) Math.ceil(fullRefillMillis);
        buckets.entrySet().removeIf(entry -> entry.getValue().markEvictedIfIdle(cutoff));
    }

    /** Visible for tests/monitoring: how many distinct keys have buckets. */
    public int bucketCount() {
        return buckets.size();
    }
}
