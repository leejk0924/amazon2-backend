package com.jk.amazon2.posting.config;

import com.jk.amazon2.posting.service.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
@EnableConfigurationProperties(BatchProperties.class)
public class BatchConfiguration {

    private static final long REQUEST_INTERVAL_MS = 2000; // 2초에 1개 요청

    @Bean
    @ConditionalOnProperty(name = "batch.rate-limiter.type", havingValue = "in-memory", matchIfMissing = true)
    public RateLimiterPort inMemoryRateLimiter() {
        return new InMemoryRateLimiter(REQUEST_INTERVAL_MS);
    }

    @Bean
    @ConditionalOnProperty(name = "batch.rate-limiter.type", havingValue = "redis")
    public RateLimiterPort redisRateLimiter(StringRedisTemplate stringRedisTemplate) {
        return new RedisRateLimiter(stringRedisTemplate, REQUEST_INTERVAL_MS);
    }

    @Bean
    public NaverBlogScraper naverBlogScraper() {
        return new NaverBlogScraper();
    }
}
