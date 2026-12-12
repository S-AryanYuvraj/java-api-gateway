package com.aryan.gateway.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Live Redis check of the Lua token bucket. Runs only when REDIS_TEST=true
 * and a Redis is reachable on localhost:6379; skipped in a plain local
 * {@code mvn test} so the suite needs no setup.
 */
@EnabledIfEnvironmentVariable(named = "REDIS_TEST", matches = "true")
class RedisRateLimiterTest {

    @Test
    void luaBucketAllowsCapacityThenRejectsWithRetryAfter() {
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6379));
        factory.afterPropertiesSet();
        try {
            StringRedisTemplate template = new StringRedisTemplate(factory);
            template.afterPropertiesSet();
            RedisRateLimiter limiter = new RedisRateLimiter(template, 3, 0.001);
            String key = "key:it-" + System.nanoTime();
            assertTrue(limiter.tryAcquire(key).allowed());
            assertTrue(limiter.tryAcquire(key).allowed());
            RateLimitResult third = limiter.tryAcquire(key);
            assertTrue(third.allowed());
            assertEquals(0, third.remainingTokens());
            RateLimitResult rejected = limiter.tryAcquire(key);
            assertFalse(rejected.allowed());
            assertTrue(rejected.retryAfterSeconds() >= 1);
        } finally {
            factory.destroy();
        }
    }
}
