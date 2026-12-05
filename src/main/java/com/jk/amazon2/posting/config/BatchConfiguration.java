package com.jk.amazon2.posting.config;

import com.jk.amazon2.posting.service.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(BatchProperties.class)
public class BatchConfiguration {

    @Bean
    public RateLimiterPort rateLimiter() {
        return new InMemoryRateLimiter(2000); // 2초에 1개 요청
    }

    @Bean
    public NaverBlogScraper naverBlogScraper() {
        return new NaverBlogScraper();
    }
}
