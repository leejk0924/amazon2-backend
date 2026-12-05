package com.jk.amazon2.posting.service;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

public class RedisRateLimiter implements RateLimiterPort {

    private static final String KEY = "rate-limiter:global";

    // 윈도우 안에 요청이 없으면 현재 시각을 기록하고 0을, 있으면 다음 요청까지 남은 밀리초를 돌려준다
    private static final RedisScript<Long> SLIDING_WINDOW = RedisScript.of("""
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local window = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
            if redis.call('ZCARD', KEYS[1]) == 0 then
                redis.call('ZADD', KEYS[1], now, now)
                redis.call('PEXPIRE', KEYS[1], window)
                return 0
            end
            local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            return tonumber(oldest[2]) + window - now
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long intervalMs;

    public RedisRateLimiter(StringRedisTemplate redisTemplate, long intervalMs) {
        this.redisTemplate = redisTemplate;
        this.intervalMs = intervalMs;
    }

    @Override
    public void acquire() {
        long waitMs;
        while ((waitMs = redisTemplate.execute(SLIDING_WINDOW, List.of(KEY), Long.toString(intervalMs))) > 0) {
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Rate limiter interrupted", e);
            }
        }
    }
}
