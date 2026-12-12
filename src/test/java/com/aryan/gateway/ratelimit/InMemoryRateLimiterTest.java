package com.aryan.gateway.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class InMemoryRateLimiterTest {

    @Test
    void keysAreIsolated() {
        AtomicLong clock = new AtomicLong(0);
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(1, 0.001, clock::get);
        assertTrue(limiter.tryAcquire("key:alice").allowed());
        assertFalse(limiter.tryAcquire("key:alice").allowed());
        // A different caller has a fresh, full bucket.
        assertTrue(limiter.tryAcquire("key:bob").allowed());
        assertEquals(2, limiter.bucketCount());
    }

    @Test
    void concurrentAcquiresNeverExceedCapacity() throws Exception {
        AtomicLong clock = new AtomicLong(0); // frozen clock: no refill during the race
        int capacity = 50;
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(capacity, 1.0, clock::get);

        int threads = 20;
        int attemptsPerThread = 25; // 500 attempts for 50 tokens
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < attemptsPerThread; i++) {
                        if (limiter.tryAcquire("key:hot").allowed()) {
                            allowed.incrementAndGet();
                        }
                    }
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(capacity, allowed.get());
    }
}
