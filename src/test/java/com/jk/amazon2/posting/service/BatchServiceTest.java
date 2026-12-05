package com.jk.amazon2.posting.service;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.posting.config.BatchProperties;
import com.jk.amazon2.posting.entity.BatchExecution;
import com.jk.amazon2.posting.exception.BatchAlreadyRunningException;
import com.jk.amazon2.posting.exception.PostingErrorCode;
import com.jk.amazon2.posting.repository.BatchExecutionRepository;
import com.jk.amazon2.member.repository.MemberRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

class BatchServiceTest {

    private static final Duration SHORT_MAX_DURATION = Duration.ofMillis(300);
    private static final Duration CALLER_JOIN_TIMEOUT = Duration.ofSeconds(5);
    private static final int MEMBERS_FOR_1001_WEEKLY_TASKS = 143;
    private static final LocalDate WEEK_START = LocalDate.of(2026, 6, 8);
    private static final LocalDate WEEK_END = WEEK_START.plusDays(6);

    @Mock
    private BatchExecutionRepository batchExecutionRepository;

    @Mock
    private MemberRepository memberRepository;

    @Mock
    private NaverBlogScraper scraper;

    private final BatchTaskProcessor batchTaskProcessor = mock(BatchTaskProcessor.class, withSettings().stubOnly());

    private final RateLimiterPort rateLimiter = new InMemoryRateLimiter(0);

    @Mock
    private WeeklyPostingSummaryService weeklyPostingSummaryService;

    private BatchService batchService;

    private final AtomicReference<BatchExecution> lastSaved = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        batchService = batchServiceWith(rateLimiter, SHORT_MAX_DURATION);
        given(batchExecutionRepository.save(any(BatchExecution.class))).willAnswer(invocation -> {
            BatchExecution saved = invocation.getArgument(0);
            lastSaved.set(saved);
            return saved;
        });
        given(memberRepository.findAll()).willReturn(List.of(Member.of("test-user", "test-name", "TECH")));
    }

    private BatchService batchServiceWith(RateLimiterPort limiter, Duration maxDuration) {
        return new BatchService(
            batchExecutionRepository,
            memberRepository,
            scraper,
            limiter,
            batchTaskProcessor,
            new BatchProperties(maxDuration),
            weeklyPostingSummaryService
        );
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
    @DisplayName("배치가 COMPLETED로 끝나면 시작일이 속한 주의 포스팅 집계 캐시를 다시 계산해 덮어쓴다")
    void executeBatch_warmsWeeklyStatisticsOfStartDateWeekWhenCompleted() {
        // given
        LocalDate tuesday = LocalDate.of(2026, 6, 9);

        // when
        batchService.executeBatch(tuesday, tuesday, "TEST");

        // then
        then(weeklyPostingSummaryService).should().refreshSummary(WEEK_START);
    }

    @Test
    @DisplayName("캐시 워밍이 실패해도 배치는 COMPLETED로 끝나고 예외를 던지지 않는다")
    void executeBatch_completesEvenWhenWarmingFails() {
        // given
        given(weeklyPostingSummaryService.refreshSummary(any())).willThrow(new IllegalStateException("캐시 워밍 실패"));
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        Throwable thrown = catchThrowable(() -> batchService.executeBatch(date, date, "TEST"));

        // then
        assertThat(thrown).isNull();
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @Timeout(10)
    @DisplayName("배치가 FAILED로 끝나도 시작일이 속한 주의 포스팅 집계 캐시를 다시 계산해 덮어쓴다")
    void executeBatch_refreshesWeeklyStatisticsWhenFailed() {
        // given
        requeueForever();
        LocalDate tuesday = LocalDate.of(2026, 6, 9);

        // when
        batchService.executeBatch(tuesday, tuesday, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        then(weeklyPostingSummaryService).should().refreshSummary(WEEK_START);
    }

    @Test
    @Timeout(10)
    @DisplayName("FAILED로 끝난 배치에서 캐시 갱신이 실패해도 배치는 FAILED로 끝나고 예외를 던지지 않는다")
    void executeBatch_failsWithoutThrowingWhenRefreshFailsAfterFailure() {
        // given
        requeueForever();
        given(weeklyPostingSummaryService.refreshSummary(any())).willThrow(new IllegalStateException("캐시 갱신 실패"));
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        Throwable thrown = catchThrowable(() -> batchService.executeBatch(date, date, "TEST"));

        // then
        assertThat(thrown).isNull();
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
    }

    @Test
    @Timeout(10)
    @DisplayName("재시도가 끝없이 쌓이면 상한 시간 안에 FAILED로 끝나고 작업 스레드가 멈춘다")
    void executeBatch_failsAndStopsWorkerWhenMaxDurationExceeded() throws InterruptedException {
        // given
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicInteger processedCount = new AtomicInteger();
        willAnswer(invocation -> {
            worker.set(Thread.currentThread());
            processedCount.incrementAndGet();
            BatchService.PostingTask task = invocation.getArgument(0);
            BlockingQueue<BatchService.PostingTask> queue = invocation.getArgument(1);
            queue.offer(task);
            return null;
        }).given(batchTaskProcessor).processTask(any(), any(), any());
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
        willAnswer(invocation -> {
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
        }).given(batchTaskProcessor).processTask(any(), any(), any());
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
        willAnswer(invocation -> {
            processedCount.incrementAndGet();
            return null;
        }).given(batchTaskProcessor).processTask(any(), any(), any());
        RateLimiterPort limiterReleasedOnlyByCancel = new RateLimiterPort() {
            @Override
            public void acquire() {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        BatchService service = batchServiceWith(limiterReleasedOnlyByCancel, SHORT_MAX_DURATION);
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        service.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        assertThat(processedCount.get()).isZero();
    }

    @Test
    @Timeout(10)
    @DisplayName("속도 제한기가 예외를 던지면 작업을 처리하지 않고 배치가 FAILED로 끝난다")
    void executeBatch_failsWithoutProcessingWhenRateLimiterThrows() {
        // given
        AtomicInteger processedCount = new AtomicInteger();
        willAnswer(invocation -> {
            processedCount.incrementAndGet();
            return null;
        }).given(batchTaskProcessor).processTask(any(), any(), any());
        RateLimiterPort unreachableLimiter = () -> {
            throw new RedisConnectionFailureException("Redis 연결 실패");
        };
        BatchService service = batchServiceWith(unreachableLimiter, Duration.ofMinutes(1));
        LocalDate date = LocalDate.of(2026, 6, 9);

        // when
        service.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        assertThat(processedCount.get()).isZero();
    }

    @Test
    @Timeout(10)
    @DisplayName("종료 유예 중 호출 스레드가 interrupt되어도 작업 스레드가 멈춘 뒤 FAILED를 저장하고 interrupt 상태를 되돌린다")
    void executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace() throws InterruptedException {
        // given
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerCancelled = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        holdWorkerIgnoringInterrupt(workerStarted, workerCancelled, releaseWorker);
        CountDownLatch failedSaved = signalFailedSave(false);
        AtomicBoolean interruptedAfterReturn = new AtomicBoolean();
        Thread caller = startCaller(batchService, interruptedAfterReturn, new AtomicReference<>());
        try {
            workerCancelled.await();

            // when
            caller.interrupt();

            // then
            assertThat(failedSaved.await(500, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            releaseWorker.countDown();
        }
        caller.join(CALLER_JOIN_TIMEOUT);
        assertThat(caller.isAlive()).isFalse();
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        assertThat(interruptedAfterReturn).isTrue();
    }

    @Test
    @Timeout(10)
    @DisplayName("종료 유예 중 받은 interrupt는 FAILED 저장이 예외로 끝나도 되돌린다")
    void executeBatch_restoresInterruptWhenFailedSaveThrows() throws InterruptedException {
        // given
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerCancelled = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        holdWorkerIgnoringInterrupt(workerStarted, workerCancelled, releaseWorker);
        signalFailedSave(true);
        AtomicBoolean interruptedAfterReturn = new AtomicBoolean();
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        Thread caller = startCaller(batchService, interruptedAfterReturn, thrown);
        try {
            workerCancelled.await();

            // when
            caller.interrupt();
            while (caller.isInterrupted()) {
                Thread.sleep(10);
            }
        } finally {
            releaseWorker.countDown();
        }

        // then
        caller.join(CALLER_JOIN_TIMEOUT);
        assertThat(caller.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
        assertThat(interruptedAfterReturn).isTrue();
    }

    @Test
    @Timeout(10)
    @DisplayName("작업 완료 대기 중 호출 스레드가 interrupt되면 작업 스레드를 먼저 멈춘 뒤 FAILED를 저장하고 interrupt 상태를 되돌린다")
    void executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting() throws InterruptedException {
        // given
        BatchService service = batchServiceWith(rateLimiter, Duration.ofMinutes(1));
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerCancelled = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        holdWorkerIgnoringInterrupt(workerStarted, workerCancelled, releaseWorker);
        CountDownLatch failedSaved = signalFailedSave(false);
        AtomicBoolean interruptedAfterReturn = new AtomicBoolean();
        Thread caller = startCaller(service, interruptedAfterReturn, new AtomicReference<>());
        try {
            workerStarted.await();

            // when
            caller.interrupt();

            // then
            assertThat(workerCancelled.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(failedSaved.await(500, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            releaseWorker.countDown();
        }
        caller.join(CALLER_JOIN_TIMEOUT);
        assertThat(caller.isAlive()).isFalse();
        assertThat(lastSaved.get().getStatus()).isEqualTo("FAILED");
        assertThat(interruptedAfterReturn).isTrue();
    }

    @Test
    @Timeout(10)
    @DisplayName("배치가 실행 중이면 두 번째 실행은 기다리지 않고 거절되며 실행 기록을 만들지 않는다")
    void executeBatch_rejectsSecondCallWhileRunning() throws InterruptedException {
        // given
        BatchService service = batchServiceWith(rateLimiter, Duration.ofMinutes(1));
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        holdWorkerIgnoringInterrupt(workerStarted, new CountDownLatch(1), releaseWorker);
        Set<BatchExecution> createdExecutions = recordSavedExecutions();
        Thread firstCaller = startCaller(service, new AtomicBoolean(), new AtomicReference<>());
        LocalDate date = LocalDate.of(2026, 6, 9);
        try {
            workerStarted.await();

            // when & then
            assertThatThrownBy(() -> service.executeBatch(date, date, "TEST"))
                    .isInstanceOf(BatchAlreadyRunningException.class)
                    .extracting("errorCode")
                    .isEqualTo(PostingErrorCode.BATCH_ALREADY_RUNNING);
            assertThat(createdExecutions).hasSize(1);
        } finally {
            releaseWorker.countDown();
        }
        firstCaller.join(CALLER_JOIN_TIMEOUT);
        assertThat(firstCaller.isAlive()).isFalse();
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("앞선 배치가 끝나면 다음 배치를 다시 실행할 수 있다")
    void executeBatch_runsAgainAfterPreviousCompleted() {
        // given
        Set<BatchExecution> createdExecutions = recordSavedExecutions();
        LocalDate date = LocalDate.of(2026, 6, 9);
        batchService.executeBatch(date, date, "TEST");

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        assertThat(createdExecutions).hasSize(2);
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("앞선 배치가 예외로 실패해도 다음 배치를 다시 실행할 수 있다")
    void executeBatch_runsAgainAfterPreviousThrew() {
        // given
        given(batchExecutionRepository.save(any(BatchExecution.class)))
                .willThrow(new IllegalStateException("실행 기록 저장 실패"))
                .willAnswer(invocation -> {
                    BatchExecution saved = invocation.getArgument(0);
                    lastSaved.set(saved);
                    return saved;
                });
        LocalDate date = LocalDate.of(2026, 6, 9);
        assertThatThrownBy(() -> batchService.executeBatch(date, date, "TEST"))
                .isInstanceOf(IllegalStateException.class);

        // when
        batchService.executeBatch(date, date, "TEST");

        // then
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @Timeout(10)
    @DisplayName("작업이 1,000개를 넘어도 배치가 모든 작업을 처리하고 COMPLETED로 끝난다")
    void executeBatch_processesAllTasksBeyondThousand() throws InterruptedException {
        // given
        BatchService service = batchServiceWith(rateLimiter, Duration.ofMinutes(1));
        AtomicInteger processedCount = new AtomicInteger();
        willAnswer(invocation -> {
            processedCount.incrementAndGet();
            return null;
        }).given(batchTaskProcessor).processTask(any(), any(), any());
        given(memberRepository.findAll()).willReturn(membersOf(MEMBERS_FOR_1001_WEEKLY_TASKS));

        // when
        Thread caller = startWeeklyBatch(service);
        try {
            caller.join(CALLER_JOIN_TIMEOUT);

            // then
            assertThat(caller.isAlive()).isFalse();
        } finally {
            stopCaller(caller);
        }
        assertThat(processedCount.get()).isEqualTo(1001);
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    @Timeout(10)
    @DisplayName("작업이 1,000개를 넘는 배치가 끝나면 다음 배치가 거절되지 않고 실행된다")
    void executeBatch_runsNextBatchAfterBatchBeyondThousand() throws InterruptedException {
        // given
        BatchService service = batchServiceWith(rateLimiter, Duration.ofMinutes(1));
        Set<BatchExecution> createdExecutions = recordSavedExecutions();
        given(memberRepository.findAll()).willReturn(membersOf(MEMBERS_FOR_1001_WEEKLY_TASKS));
        Thread firstCaller = startWeeklyBatch(service);
        try {
            firstCaller.join(CALLER_JOIN_TIMEOUT);
            assertThat(firstCaller.isAlive()).isFalse();
            assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");

            // when
            Throwable thrown = catchThrowable(() -> service.executeBatch(WEEK_START, WEEK_END, "TEST"));

            // then
            assertThat(thrown).isNull();
        } finally {
            stopCaller(firstCaller);
        }
        assertThat(createdExecutions).hasSize(2);
        assertThat(lastSaved.get().getStatus()).isEqualTo("COMPLETED");
    }

    private void requeueForever() {
        willAnswer(invocation -> {
            BatchService.PostingTask task = invocation.getArgument(0);
            BlockingQueue<BatchService.PostingTask> queue = invocation.getArgument(1);
            queue.offer(task);
            return null;
        }).given(batchTaskProcessor).processTask(any(), any(), any());
    }

    private List<Member> membersOf(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> Member.of("user-" + i, "name-" + i, "TECH"))
                .toList();
    }

    private Thread startWeeklyBatch(BatchService service) {
        Thread caller = new Thread(() -> service.executeBatch(WEEK_START, WEEK_END, "TEST"));
        caller.start();
        return caller;
    }

    private void stopCaller(Thread caller) throws InterruptedException {
        caller.interrupt();
        caller.join(CALLER_JOIN_TIMEOUT);
    }

    private Set<BatchExecution> recordSavedExecutions() {
        Set<BatchExecution> saved = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        given(batchExecutionRepository.save(any(BatchExecution.class))).willAnswer(invocation -> {
            BatchExecution execution = invocation.getArgument(0);
            saved.add(execution);
            lastSaved.set(execution);
            return execution;
        });
        return saved;
    }

    private void holdWorkerIgnoringInterrupt(CountDownLatch workerStarted, CountDownLatch workerCancelled,
                                             CountDownLatch releaseWorker) {
        willAnswer(invocation -> {
            workerStarted.countDown();
            while (true) {
                try {
                    releaseWorker.await();
                    return null;
                } catch (InterruptedException e) {
                    workerCancelled.countDown();
                }
            }
        }).given(batchTaskProcessor).processTask(any(), any(), any());
    }

    private CountDownLatch signalFailedSave(boolean throwOnFailed) {
        CountDownLatch failedSaved = new CountDownLatch(1);
        given(batchExecutionRepository.save(any(BatchExecution.class))).willAnswer(invocation -> {
            BatchExecution saved = invocation.getArgument(0);
            lastSaved.set(saved);
            if ("FAILED".equals(saved.getStatus())) {
                failedSaved.countDown();
                if (throwOnFailed) {
                    throw new IllegalStateException("FAILED 저장 실패");
                }
            }
            return saved;
        });
        return failedSaved;
    }

    private Thread startCaller(BatchService service, AtomicBoolean interruptedAfterReturn,
                               AtomicReference<RuntimeException> thrown) {
        LocalDate date = LocalDate.of(2026, 6, 9);
        Thread caller = new Thread(() -> {
            try {
                service.executeBatch(date, date, "TEST");
            } catch (RuntimeException e) {
                thrown.set(e);
            } finally {
                interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
            }
        });
        caller.start();
        return caller;
    }
}
