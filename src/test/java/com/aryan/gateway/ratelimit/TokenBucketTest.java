package com.aryan.gateway.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TokenBucketTest {

    @Test
    void burstUpToCapacityThenRejects() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(3, 1.0, clock::get);
        assertTrue(bucket.tryAcquire().allowed());
        assertTrue(bucket.tryAcquire().allowed());
        RateLimitResult third = bucket.tryAcquire();
        assertTrue(third.allowed());
        assertEquals(0, third.remainingTokens());
        assertFalse(bucket.tryAcquire().allowed());
    }

    @Test
    void refillsOverTimeAndCapsAtCapacity() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(2, 1.0, clock::get); // 1 token/sec
        bucket.tryAcquire();
        bucket.tryAcquire();
        assertFalse(bucket.tryAcquire().allowed());

        clock.addAndGet(1000); // +1 token
        assertTrue(bucket.tryAcquire().allowed());
        assertFalse(bucket.tryAcquire().allowed());

        clock.addAndGet(60_000); // long idle: caps at capacity, no hoarding
        assertTrue(bucket.tryAcquire().allowed());
        assertTrue(bucket.tryAcquire().allowed());
        assertFalse(bucket.tryAcquire().allowed());
    }

    @Test
    void retryAfterReflectsDeficit() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(1, 0.5, clock::get); // 1 token per 2s
        assertTrue(bucket.tryAcquire().allowed());
        RateLimitResult rejected = bucket.tryAcquire();
        assertFalse(rejected.allowed());
        assertEquals(2, rejected.retryAfterSeconds());
    }
}
