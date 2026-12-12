package com.aryan.gateway.ratelimit;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Plain-Java self-check for the framework-free core: no JUnit, no Spring.
 * Compiles and runs with javac/java alone (see scripts/run-core-check.sh),
 * for machines without Maven. Exits non-zero on the first failure.
 */
public final class CoreSelfCheck {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) {
            System.out.println("FAIL: " + name);
            System.exit(1);
        }
        passed++;
        System.out.println("ok: " + name);
    }

    public static void main(String[] args) {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(2, 1.0, clock::get);
        check("burst 1 allowed", bucket.tryAcquire().allowed());
        check("burst 2 allowed", bucket.tryAcquire().allowed());
        RateLimitResult rejected = bucket.tryAcquire();
        check("burst 3 rejected", !rejected.allowed());
        check("retry-after is 1s", rejected.retryAfterSeconds() == 1);
        clock.addAndGet(1000);
        check("refill after 1s", bucket.tryAcquire().allowed());

        InMemoryRateLimiter limiter = new InMemoryRateLimiter(1, 0.001, clock::get);
        check("key A first allowed", limiter.tryAcquire("key:a").allowed());
        check("key A second rejected", !limiter.tryAcquire("key:a").allowed());
        check("key B isolated", limiter.tryAcquire("key:b").allowed());

        InMemoryRateLimiter sweeping = new InMemoryRateLimiter(1, 1.0, clock::get, 2);
        sweeping.tryAcquire("key:x");
        sweeping.tryAcquire("key:y");
        clock.addAndGet(2_000); // idle past full-refill time (1s)
        check("new key allowed after idle period", sweeping.tryAcquire("key:z").allowed());
        check("idle buckets evicted", sweeping.bucketCount() == 1);
        check("evicted key returns with full bucket", sweeping.tryAcquire("key:x").allowed());

        System.out.println("CoreSelfCheck: " + passed + " checks passed");
    }
}
