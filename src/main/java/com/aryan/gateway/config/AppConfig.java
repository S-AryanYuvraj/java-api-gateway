package com.aryan.gateway.config;

import com.aryan.gateway.ratelimit.InMemoryRateLimiter;
import com.aryan.gateway.ratelimit.RateLimiter;
import com.aryan.gateway.ratelimit.RedisRateLimiter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class AppConfig {

    /**
     * One flag picks the store. Default in-memory: zero setup, correct for a
     * single instance. store=redis shares limits across instances.
     * StringRedisTemplate is auto-configured by Spring Boot either way, but
     * no connection is opened unless the Redis limiter is actually used.
     */
    @Bean
    public RateLimiter rateLimiter(GatewayProperties props, StringRedisTemplate redis) {
        var rl = props.rateLimit();
        if ("redis".equalsIgnoreCase(rl.store())) {
            return new RedisRateLimiter(redis, rl.capacity(), rl.refillPerSecond());
        }
        return new InMemoryRateLimiter(rl.capacity(), rl.refillPerSecond());
    }
}
