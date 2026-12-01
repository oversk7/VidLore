package com.example.server.service.ratelimit;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 基于 Redis + Lua 的多级令牌桶。
 *
 * <p>多个桶（比如用户级 + 全局）在同一段脚本里判断：全部有令牌才一起扣减，
 * 任意一个不够就都不扣，避免"用户桶扣了、全局桶没过"白扣额度。
 * Redis 不可用时异常直接抛给调用方，由调用方决定拒绝还是降级。
 */
@Component
public class TokenBucketLimiter {

    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>();

    static {
        SCRIPT.setLocation(new ClassPathResource("lua/token_bucket.lua"));
        SCRIPT.setResultType(List.class);
    }

    private final StringRedisTemplate redisTemplate;

    public TokenBucketLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * @param key           桶在 Redis 里的 key
     * @param capacity      桶容量，也就是允许的最大突发次数
     * @param refillEvery   每隔多久补 1 个令牌
     */
    public record Bucket(String key, int capacity, Duration refillEvery) {
        public Bucket {
            if (capacity < 1) throw new IllegalArgumentException("capacity must be >= 1");
            if (refillEvery.toMillis() < 1) throw new IllegalArgumentException("refillEvery must be >= 1ms");
        }
    }

    /** @param retryAfter 被拒绝时，最快多久以后可以再试；放行时为 0。 */
    public record Result(boolean allowed, Duration retryAfter) {
    }

    public Result tryAcquire(Bucket... buckets) {
        if (buckets.length == 0) throw new IllegalArgumentException("at least one bucket");
        List<String> keys = new ArrayList<>(buckets.length);
        Object[] args = new Object[buckets.length * 2];
        for (int i = 0; i < buckets.length; i++) {
            keys.add(buckets[i].key());
            args[2 * i] = String.valueOf(buckets[i].capacity());
            args[2 * i + 1] = String.valueOf(buckets[i].refillEvery().toMillis());
        }
        List<?> reply = redisTemplate.execute(SCRIPT, keys, args);
        if (reply == null || reply.size() < 2) {
            throw new IllegalStateException("unexpected token bucket reply: " + reply);
        }
        boolean allowed = ((Number) reply.get(0)).longValue() == 1L;
        long waitMs = ((Number) reply.get(1)).longValue();
        return new Result(allowed, Duration.ofMillis(allowed ? 0 : waitMs));
    }
}
