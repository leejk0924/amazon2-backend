package com.jk.amazon2.posting.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryRateLimiterTest {

    private static final long INTERVAL_MS = 2000;

    @Test
    @DisplayName("첫 요청은 기다리지 않고 바로 허용한다")
    void acquire_allowsFirstRequestImmediately() {
        // given
        InMemoryRateLimiter rateLimiter = new InMemoryRateLimiter(INTERVAL_MS);
        long start = System.currentTimeMillis();

        // when
        rateLimiter.acquire();

        // then
        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed).isLessThan(100);
    }

    @Test
    @DisplayName("이어진 요청은 간격(2초)만큼 기다린 뒤 허용한다")
    void acquire_waitsIntervalForSecondRequest() {
        // given
        InMemoryRateLimiter rateLimiter = new InMemoryRateLimiter(INTERVAL_MS);
        long start = System.currentTimeMillis();

        // when
        rateLimiter.acquire();
        rateLimiter.acquire();

        // then
        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed).isGreaterThanOrEqualTo(1900);
    }

    @Test
    @Timeout(5)
    @DisplayName("간격을 기다리는 중 interrupt되면 대기를 멈추고 interrupt 상태를 남긴 채 예외를 던진다")
    void acquire_stopsWaitingWhenInterrupted() throws InterruptedException {
        // given
        InMemoryRateLimiter rateLimiter = new InMemoryRateLimiter(60_000);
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

        // when
        waiter.interrupt();
        waiter.join(1000);

        // then
        assertThat(waiter.isAlive()).isFalse();
        assertThat(thrown.get()).hasCauseInstanceOf(InterruptedException.class);
        assertThat(interruptedAfterReturn).isTrue();
    }
}
