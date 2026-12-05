package com.jk.amazon2.posting.config;

import com.jk.amazon2.posting.service.InMemoryRateLimiter;
import com.jk.amazon2.posting.service.RateLimiterPort;
import com.jk.amazon2.posting.service.RedisRateLimiter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("Rate Limiter 빈 선택")
class BatchConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(BatchConfiguration.class)
            .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class));

    @Test
    @DisplayName("batch.rate-limiter.type이 없으면 인메모리 Rate Limiter를 쓴다")
    void usesInMemoryWhenTypeIsMissing() {
        // given, when
        contextRunner.run(context -> {
            // then
            assertThat(context).hasSingleBean(RateLimiterPort.class);
            assertThat(context.getBean(RateLimiterPort.class)).isInstanceOf(InMemoryRateLimiter.class);
        });
    }

    @Test
    @DisplayName("batch.rate-limiter.type=in-memory이면 인메모리 Rate Limiter를 쓴다")
    void usesInMemoryWhenTypeIsInMemory() {
        // given
        ApplicationContextRunner runner = contextRunner.withPropertyValues("batch.rate-limiter.type=in-memory");

        // when
        runner.run(context -> {
            // then
            assertThat(context).hasSingleBean(RateLimiterPort.class);
            assertThat(context.getBean(RateLimiterPort.class)).isInstanceOf(InMemoryRateLimiter.class);
        });
    }

    @Test
    @DisplayName("batch.rate-limiter.type=redis이면 Redis Rate Limiter를 쓴다")
    void usesRedisWhenTypeIsRedis() {
        // given
        ApplicationContextRunner runner = contextRunner.withPropertyValues("batch.rate-limiter.type=redis");

        // when
        runner.run(context -> {
            // then
            assertThat(context).hasSingleBean(RateLimiterPort.class);
            assertThat(context.getBean(RateLimiterPort.class)).isInstanceOf(RedisRateLimiter.class);
        });
    }
}
