package com.jk.amazon2.posting.service;

import com.jk.amazon2.testsupport.TestRedisContainerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.test.autoconfigure.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
@DataRedisTest
@Import(TestRedisContainerConfig.class)
@DisplayName("[통합] Redis 전역 Rate Limiter")
class RedisRateLimiterIntegrationTest {

    private static final String KEY = "rate-limiter:global";
    private static final long INTERVAL_MS = 500;
    private static final long TOLERANCE_MS = 100;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        redisTemplate.delete(KEY);
    }

    @Test
    @DisplayName("첫 요청은 바로 허용하고, 이어진 요청은 앞 요청과 간격만큼 떨어져 허용한다")
    void acquire_keepsIntervalBetweenConsecutiveCalls() {
        // given
        RedisRateLimiter rateLimiter = new RedisRateLimiter(redisTemplate, INTERVAL_MS);
        long start = System.nanoTime();

        // when
        rateLimiter.acquire();
        long first = System.nanoTime();
        rateLimiter.acquire();
        long second = System.nanoTime();
        rateLimiter.acquire();
        long third = System.nanoTime();

        // then
        assertThat(millisBetween(start, first)).isLessThan(TOLERANCE_MS);
        assertThat(millisBetween(first, second)).isGreaterThanOrEqualTo(INTERVAL_MS - TOLERANCE_MS);
        assertThat(millisBetween(second, third)).isGreaterThanOrEqualTo(INTERVAL_MS - TOLERANCE_MS);
    }

    @Test
    @Timeout(10)
    @DisplayName("서로 다른 인스턴스 두 개가 동시에 요청해도 같은 키를 써서 모든 요청 사이에 간격을 지킨다")
    void acquire_sharesIntervalAcrossInstances() throws InterruptedException {
        // given
        RedisRateLimiter instanceA = new RedisRateLimiter(redisTemplate, INTERVAL_MS);
        RedisRateLimiter instanceB = new RedisRateLimiter(redisTemplate, INTERVAL_MS);
        List<Long> acquiredAt = Collections.synchronizedList(new ArrayList<>());
        Thread workerA = acquireTwice(instanceA, acquiredAt);
        Thread workerB = acquireTwice(instanceB, acquiredAt);

        // when
        workerA.start();
        workerB.start();
        workerA.join();
        workerB.join();

        // then
        List<Long> sorted = acquiredAt.stream().sorted().toList();
        assertThat(sorted).hasSize(4);
        for (int i = 1; i < sorted.size(); i++) {
            assertThat(millisBetween(sorted.get(i - 1), sorted.get(i)))
                    .isGreaterThanOrEqualTo(INTERVAL_MS - TOLERANCE_MS);
        }
    }

    @Test
    @Timeout(5)
    @DisplayName("간격을 기다리는 중 interrupt되면 대기를 멈추고 interrupt 상태를 남긴 채 예외를 던진다")
    void acquire_stopsWaitingWhenInterrupted() throws InterruptedException {
        // given
        RedisRateLimiter rateLimiter = new RedisRateLimiter(redisTemplate, 60_000);
        rateLimiter.acquire();
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        AtomicBoolean interruptedAfterReturn = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            try {
                rateLimiter.acquire();
            } catch (RuntimeException e) {
                thrown.set(e);
            }
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        });
        waiter.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!isSleepingInRateLimiter(waiter) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(isSleepingInRateLimiter(waiter)).as("워커가 제한기 sleep에 들어갔다").isTrue();

            // when
            waiter.interrupt();
            waiter.join(1000);

            // then
            assertThat(waiter.isAlive()).isFalse();
            assertThat(thrown.get()).hasCauseInstanceOf(InterruptedException.class);
            assertThat(interruptedAfterReturn).isTrue();
        } finally {
            waiter.interrupt();
            waiter.join(1000);
        }
    }

    @Test
    @DisplayName("Redis에 연결할 수 없으면 예외를 삼키지 않고 호출자에게 던진다")
    void acquire_throwsWhenRedisIsUnreachable() {
        // given
        LettuceConnectionFactory unreachable =
                new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", closedPort()));
        unreachable.afterPropertiesSet();
        unreachable.start();
        RedisRateLimiter rateLimiter = new RedisRateLimiter(new StringRedisTemplate(unreachable), INTERVAL_MS);

        try {
            // when, then
            assertThatThrownBy(rateLimiter::acquire).isInstanceOf(DataAccessException.class);
        } finally {
            unreachable.destroy();
        }
    }

    private Thread acquireTwice(RedisRateLimiter rateLimiter, List<Long> acquiredAt) {
        return new Thread(() -> {
            for (int i = 0; i < 2; i++) {
                rateLimiter.acquire();
                acquiredAt.add(System.nanoTime());
            }
        });
    }

    private static boolean isSleepingInRateLimiter(Thread thread) {
        StackTraceElement[] frames = thread.getStackTrace();
        for (int i = 1; i < frames.length; i++) {
            if (frames[i].getClassName().equals(RedisRateLimiter.class.getName())
                    && frames[i - 1].getClassName().equals(Thread.class.getName())
                    && frames[i - 1].getMethodName().equals("sleep")) {
                return true;
            }
        }
        return false;
    }

    private static long millisBetween(long startNanos, long endNanos) {
        return TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos);
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
