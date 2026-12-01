package com.example.server.service.ratelimit;

import com.example.server.service.ratelimit.TokenBucketLimiter.Bucket;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需要真实 Redis：REDIS_IT=true，地址取 REDIS_HOST / REDIS_PORT（默认 localhost:6379）。
 * CI 没有 Redis，默认跳过。
 */
@EnabledIfEnvironmentVariable(named = "REDIS_IT", matches = "true")
class TokenBucketLimiterRedisTest {

    private static final String USER = "it:limit:user";
    private static final String GLOBAL = "it:limit:global";

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static TokenBucketLimiter limiter;

    @BeforeAll
    static void connect() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "localhost");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        limiter = new TokenBucketLimiter(redis);
    }

    @AfterAll
    static void close() {
        redis.delete(List.of(USER, GLOBAL));
        factory.destroy();
    }

    @BeforeEach
    void clean() {
        redis.delete(List.of(USER, GLOBAL));
    }

    @Test
    void allowsBurstUpToCapacityThenRejectsWithRetryAfter() {
        Bucket user = new Bucket(USER, 3, Duration.ofSeconds(10));
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire(user).allowed());

        TokenBucketLimiter.Result rejected = limiter.tryAcquire(user);
        assertFalse(rejected.allowed());
        assertTrue(rejected.retryAfter().toMillis() > 0
                && rejected.retryAfter().toMillis() <= 10_000, rejected.toString());
        Long ttl = redis.getExpire(USER, TimeUnit.MILLISECONDS);
        assertTrue(ttl != null && ttl > 0 && ttl <= 30_000, "ttl=" + ttl);
    }

    @Test
    void refillsGraduallyInsteadOfAllAtOnce() throws InterruptedException {
        Bucket user = new Bucket(USER, 2, Duration.ofMillis(300));
        assertTrue(limiter.tryAcquire(user).allowed());
        assertTrue(limiter.tryAcquire(user).allowed());
        assertFalse(limiter.tryAcquire(user).allowed());

        Thread.sleep(350);
        assertTrue(limiter.tryAcquire(user).allowed(), "one token refilled");
        assertFalse(limiter.tryAcquire(user).allowed(), "only one token refilled");
    }

    @Test
    void doesNotChargeUserBucketWhenGlobalBucketIsEmpty() {
        Bucket user = new Bucket(USER, 5, Duration.ofSeconds(10));
        Bucket global = new Bucket(GLOBAL, 1, Duration.ofSeconds(10));
        assertTrue(limiter.tryAcquire(user, global).allowed());
        assertFalse(limiter.tryAcquire(user, global).allowed());
        assertFalse(limiter.tryAcquire(user, global).allowed());

        // 全局桶拒绝的两次没有扣用户桶：用户桶还剩 4 个。
        assertEquals("4", redis.opsForHash().get(USER, "tokens"));
    }

    @Test
    void concurrentRequestsNeverExceedCapacity() throws Exception {
        Bucket user = new Bucket(USER, 10, Duration.ofMinutes(1));
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (limiter.tryAcquire(user).allowed()) allowed.incrementAndGet();
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(10, allowed.get());
    }
}
