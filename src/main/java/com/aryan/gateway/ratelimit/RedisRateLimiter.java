package com.aryan.gateway.ratelimit;

import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Distributed token bucket backed by Redis, for when the gateway runs as
 * more than one instance and all instances must share one limit per key.
 *
 * The whole check-and-consume runs as a single Lua script. That matters:
 * Redis executes scripts atomically, so two gateway instances racing for the
 * same key cannot both read "1 token left" and both pass. A naive
 * GET-then-SET from Java would have exactly that race.
 *
 * State per key is a Redis hash {@code ratelimit:<key>} with fields
 * {@code tokens} (float) and {@code ts} (last refill, epoch millis from
 * Redis's own clock, so gateway clock skew cannot corrupt refill math).
 * The key expires after the bucket would have fully refilled, so idle
 * callers clean themselves up. Keys handed to this class are already hashed
 * by the web filter, so raw API keys never appear in Redis.
 *
 * Enabled with {@code gateway.rate-limit.store=redis}. If Redis is down,
 * tryAcquire throws and the web filter answers 503 (fail-closed): requests
 * are rejected rather than silently unlimited.
 */
public final class RedisRateLimiter implements RateLimiter {

    private static final String LUA = """
            local capacity = tonumber(ARGV[1])
            local refill = tonumber(ARGV[2])
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local ts = tonumber(data[2])
            if tokens == nil then
              tokens = capacity
              ts = now
            end
            local elapsed = math.max(0, now - ts)
            tokens = math.min(capacity, tokens + elapsed / 1000.0 * refill)
            local allowed = 0
            local retry = 0
            if tokens >= 1.0 then
              tokens = tokens - 1.0
              allowed = 1
            else
              retry = math.max(1, math.ceil((1.0 - tokens) / refill))
            end
            redis.call('HMSET', KEYS[1], 'tokens', tokens, 'ts', now)
            redis.call('PEXPIRE', KEYS[1], math.ceil(capacity / refill * 1000) + 1000)
            return {allowed, math.floor(tokens), retry}
            """;

    private final StringRedisTemplate redis;
    private final long capacity;
    private final double refillPerSecond;
    private final DefaultRedisScript<List> script;

    public RedisRateLimiter(StringRedisTemplate redis, long capacity, double refillPerSecond) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (!Double.isFinite(refillPerSecond) || refillPerSecond <= 0) {
            throw new IllegalArgumentException("refillPerSecond must be a positive finite number");
        }
        this.redis = redis;
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.script = new DefaultRedisScript<>(LUA, List.class);
    }

    @Override
    @SuppressWarnings("unchecked")
    public RateLimitResult tryAcquire(String key) {
        List<Long> out = redis.execute(script, List.of("ratelimit:" + key),
                String.valueOf(capacity), String.valueOf(refillPerSecond));
        if (out == null || out.size() < 3 || out.get(0) == null
                || out.get(1) == null || out.get(2) == null) {
            throw new IllegalStateException("unexpected response from Redis rate-limit script");
        }
        boolean allowed = out.get(0) == 1L;
        return new RateLimitResult(allowed, out.get(1), capacity, out.get(2));
    }
}
