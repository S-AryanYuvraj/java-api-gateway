package com.aryan.gateway.config;

import com.aryan.gateway.ratelimit.InMemoryRateLimiter;
import com.aryan.gateway.ratelimit.RateLimiter;
import com.aryan.gateway.ratelimit.RedisRateLimiter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class AppConfig {

    /**
     * Per-identity limiter (API key / user id / IP). One config flag picks
     * the store: in-memory for a single instance, Redis for a shared limit
     * across instances. An unknown store value fails startup, because silently
     * falling back to in-memory would quietly un-share the limit.
     * StringRedisTemplate is auto-configured either way, but no connection
     * is opened unless the Redis limiter is actually used.
     */
    @Bean
    public RateLimiter rateLimiter(GatewayProperties props, StringRedisTemplate redis) {
        var rl = props.rateLimit();
        return newLimiter(rl.store(), rl.capacity(), rl.refillPerSecond(), redis);
    }

    /**
     * Per-IP ceiling limiter, with capacity/refill scaled by
     * ip-capacity-multiplier. Identity headers are not validated credentials,
     * so without this a caller could rotate X-Api-Key values and get a fresh
     * bucket every request; the IP ceiling bounds that to the multiplier.
     */
    @Bean
    @Qualifier("ipRateLimiter")
    public RateLimiter ipRateLimiter(GatewayProperties props, StringRedisTemplate redis) {
        var rl = props.rateLimit();
        long capacity = Math.multiplyExact(rl.capacity(), rl.ipCapacityMultiplier());
        double refill = rl.refillPerSecond() * rl.ipCapacityMultiplier();
        return newLimiter(rl.store(), capacity, refill, redis);
    }

    private RateLimiter newLimiter(String store, long capacity, double refillPerSecond,
                                   StringRedisTemplate redis) {
        return switch (store) {
            case "memory" -> new InMemoryRateLimiter(capacity, refillPerSecond);
            case "redis" -> new RedisRateLimiter(redis, capacity, refillPerSecond);
            default -> throw new IllegalStateException(
                    "gateway.rate-limit.store must be 'memory' or 'redis', got: " + store);
        };
    }
}
