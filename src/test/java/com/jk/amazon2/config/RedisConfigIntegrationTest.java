package com.jk.amazon2.config;

import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.test.autoconfigure.DataRedisTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@DataRedisTest
@Import({RedisConfig.class, RedisConfigIntegrationTest.RedisContainerConfig.class})
class RedisConfigIntegrationTest {

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @DisplayName("[성공 케이스] - 저장한 객체를 같은 타입과 값으로 다시 읽는다")
    @Test
    void roundTripsValueWithItsType() {
        // given
        String key = "redis-config-test:sample";
        CachedSample saved = new CachedSample("weekly", 3L, LocalDate.of(2026, 11, 30), List.of("a", "b"));

        // when
        redisTemplate.opsForValue().set(key, saved);
        Object found = redisTemplate.opsForValue().get(key);

        // then
        assertThat(found).isInstanceOf(CachedSample.class).isEqualTo(saved);
    }

    record CachedSample(String name, long count, LocalDate weekStart, List<String> tags) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisContainerConfig {
        @Bean
        @ServiceConnection
        RedisContainer redisContainer() {
            return new RedisContainer("redis:7.4");
        }
    }
}
