package com.jk.amazon2.posting.service;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.posting.config.BatchProperties;
import com.jk.amazon2.posting.entity.BatchExecution;
import com.jk.amazon2.posting.repository.BatchExecutionRepository;
import com.jk.amazon2.member.repository.MemberRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class BatchServiceTest {

    private static final Duration SHORT_MAX_DURATION = Duration.ofMillis(300);

    @Mock
    private BatchExecutionRepository batchExecutionRepository;

    @Mock
    private MemberRepository memberRepository;

    @Mock
    private NaverBlogScraper scraper;

    private final BatchTaskProcessor batchTaskProcessor = mock(BatchTaskProcessor.class, withSettings().stubOnly());

    private final RateLimiter rateLimiter = new RateLimiter(0);

    private BatchService batchService;

    private final AtomicReference<BatchExecution> lastSaved = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        batchService = new BatchService(
            batchExecutionRepository,
            memberRepository,
            scraper,
            rateLimiter,
            batchTaskProcessor,
            new BatchProperties(SHORT_MAX_DURATION)
        );
        when(batchExecutionRepository.save(any(BatchExecution.class))).thenAnswer(invocation -> {
            BatchExecution saved = invocation.getArgument(0);
            lastSaved.set(saved);
            return saved;
        });
        when(memberRepository.findAll()).thenReturn(List.of(Member.of("test-user", "test-name", "TECH")));
    }

    @Test
    void testExecuteBatch() {
        assertThat(batchService).isNotNull();
    }

    @Test
    @DisplayName("모든 작업이 정상 처리되면 실행이 COMPLETED로 끝난다")
    void executeBatch_completesWhenQueueDrains() {
        // given
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @Timeout(10)
    @DisplayName("재시도가 끝없이 쌓이면 상한 시간 안에 FAILED로 끝나고 작업 스레드가 멈춘다")
    void executeBatch_failsAndStopsWorkerWhenMaxDurationExceeded() throws InterruptedException {
        // given
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicInteger processedCount = new AtomicInteger();
        doAnswer(invocation -> {
            worker.set(Thread.currentThread());
            processedCount.incrementAndGet();
            BatchService.PostingTask task = invocation.getArgument(0);
            BlockingQueue<BatchService.PostingTask> queue = invocation.getArgument(1);
            queue.offer(task);
            return null;
        }).when(batchTaskProcessor).processTask(any(), any(), any());
        LocalDate date = LocalDate.of(2026, 6, 9);
        long startedAt = System.nanoTime();

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
        assertThat(elapsed).isLessThan(SHORT_MAX_DURATION.plusSeconds(5));
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");

        worker.get().join(Duration.ofSeconds(1));
        assertThat(worker.get().isAlive()).isFalse();
        int countAfterStop = processedCount.get();
        Thread.sleep(200);
        assertThat(processedCount.get()).isEqualTo(countAfterStop);
    }

    @Test
    @Timeout(10)
    @DisplayName("처리기가 interrupt를 삼키고 재큐잉해도 상한 뒤에는 처리 호출이 늘지 않는다")
    void executeBatch_stopsWhenProcessorSwallowsInterrupt() throws InterruptedException {
        // given
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicInteger processedCount = new AtomicInteger();
        doAnswer(invocation -> {
            worker.set(Thread.currentThread());
            processedCount.incrementAndGet();
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            BatchService.PostingTask task = invocation.getArgument(0);
            BlockingQueue<BatchService.PostingTask> queue = invocation.getArgument(1);
            queue.offer(task);
            return null;
        }).when(batchTaskProcessor).processTask(any(), any(), any());
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        worker.get().join(Duration.ofSeconds(1));
        assertThat(worker.get().isAlive()).isFalse();
        int countAfterStop = processedCount.get();
        Thread.sleep(200);
        assertThat(processedCount.get()).isEqualTo(countAfterStop);
    }

    @Test
    @Timeout(10)
    @DisplayName("속도 제한 대기 중에 상한을 넘기면 이미 꺼낸 작업도 처리하지 않는다")
    void executeBatch_doesNotStartPolledTaskAfterMaxDuration() throws InterruptedException {
        // given
        AtomicInteger processedCount = new AtomicInteger();
        doAnswer(invocation -> {
            processedCount.incrementAndGet();
            return null;
        }).when(batchTaskProcessor).processTask(any(), any(), any());
        CountDownLatch limiterHeld = new CountDownLatch(1);
        Thread limiterHolder = new Thread(() -> {
            synchronized (rateLimiter) {
                limiterHeld.countDown();
                try {
                    Thread.sleep(SHORT_MAX_DURATION.plusMillis(500).toMillis());
                } catch (InterruptedException ignored) {
                }
            }
        });
        limiterHolder.start();
        limiterHeld.await();
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        assertThat(processedCount.get()).isZero();
    }
}
