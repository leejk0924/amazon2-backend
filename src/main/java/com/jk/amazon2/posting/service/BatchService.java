package com.jk.amazon2.posting.service;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.posting.config.BatchProperties;
import com.jk.amazon2.posting.entity.BatchExecution;
import com.jk.amazon2.posting.exception.BatchAlreadyRunningException;
import com.jk.amazon2.posting.repository.BatchExecutionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@RequiredArgsConstructor
public class BatchService {

    private static final Duration WORKER_STOP_TIMEOUT = Duration.ofSeconds(30);

    private final BatchExecutionRepository batchExecutionRepository;
    private final MemberRepository memberRepository;
    private final NaverBlogScraper scraper;
    private final RateLimiter rateLimiter;
    private final BatchTaskProcessor batchTaskProcessor;
    private final BatchProperties batchProperties;
    private final StatisticsService statisticsService;
    private final AtomicBoolean running = new AtomicBoolean();

    // @Transactional 제거 - async 스레드와 트랜잭션 경계를 분리
    public Long executeBatch(LocalDate startDate, LocalDate endDate, String batchType) {
        if (!running.compareAndSet(false, true)) {
            throw new BatchAlreadyRunningException();
        }
        try {
            return runBatch(startDate, endDate, batchType);
        } finally {
            running.set(false);
        }
    }

    private Long runBatch(LocalDate startDate, LocalDate endDate, String batchType) {
        BatchExecution execution = createExecution(batchType, startDate, endDate);

        log.info("[BATCH] Posting batch started - type={}, period={}~{}",
                batchType, startDate, endDate);

        BlockingQueue<PostingTask> queue = new LinkedBlockingQueue<>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicBoolean cancelled = new AtomicBoolean();

        try {
            List<Member> members = memberRepository.findAll();
            prepareQueue(queue, members, startDate, endDate);

            Future<?> future = executor.submit(() -> processQueue(queue, execution, cancelled));
            future.get(batchProperties.maxDuration().toMillis(), TimeUnit.MILLISECONDS);

            completeExecution(execution);
            warmWeeklyStatistics(startDate);

            log.info("[BATCH] Posting batch completed - total={}, success={}, retry={}, failed={}",
                    execution.getTotalCount(), execution.getSuccessCount(),
                    execution.getRetryCount(), execution.getFailedCount());

        } catch (InterruptedException e) {
            stopWorkerThenFail(executor, cancelled, execution, true);
            log.error("[BATCH] Batch interrupted", e);
        } catch (ExecutionException e) {
            failExecution(execution);
            log.error("[BATCH] Batch failed", e.getCause());
        } catch (TimeoutException e) {
            stopWorkerThenFail(executor, cancelled, execution, false);
            log.error("[BATCH] Batch exceeded max duration - maxDuration={}, total={}, success={}, retry={}, failed={}",
                    batchProperties.maxDuration(), execution.getTotalCount(), execution.getSuccessCount(),
                    execution.getRetryCount(), execution.getFailedCount());
        } finally {
            cancelWorker(executor, cancelled);
        }

        return execution.getId();
    }

    public Optional<String> findExecutionStatus(Long executionId) {
        return batchExecutionRepository.findById(executionId)
                .map(BatchExecution::getStatus);
    }

    @Transactional
    public BatchExecution createExecution(String batchType, LocalDate startDate, LocalDate endDate) {
        BatchExecution execution = new BatchExecution(batchType, startDate, endDate);
        return batchExecutionRepository.save(execution);
    }

    @Transactional
    public void completeExecution(BatchExecution execution) {
        execution.complete();
        batchExecutionRepository.save(execution);
    }

    @Transactional
    public void failExecution(BatchExecution execution) {
        execution.fail();
        batchExecutionRepository.save(execution);
    }

    private void warmWeeklyStatistics(LocalDate startDate) {
        LocalDate weekStartDate = startDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        try {
            statisticsService.evictWeeklyStatistics(weekStartDate);
            statisticsService.getWeeklyStatistics(weekStartDate);
        } catch (RuntimeException e) {
            log.warn("[BATCH] Weekly statistics cache warming failed - weekStartDate={}", weekStartDate, e);
        }
    }

    private void prepareQueue(BlockingQueue<PostingTask> queue, List<Member> members,
                              LocalDate startDate, LocalDate endDate) {
        for (Member member : members) {
            LocalDate current = startDate;
            while (!current.isAfter(endDate)) {
                try {
                    queue.put(new PostingTask(member.getId(), member.getNickname(), current, getDayOfWeekKr(current)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.error("Queue interrupted while preparing", e);
                }
                current = current.plusDays(1);
            }
        }
    }

    private void stopWorkerThenFail(ExecutorService executor, AtomicBoolean cancelled,
                                    BatchExecution execution, boolean callerInterrupted) {
        cancelWorker(executor, cancelled);
        boolean interruptedDuringGrace = awaitWorkerStop(executor);
        try {
            failExecution(execution);
        } finally {
            if (callerInterrupted || interruptedDuringGrace) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void cancelWorker(ExecutorService executor, AtomicBoolean cancelled) {
        cancelled.set(true);
        executor.shutdownNow();
    }

    private boolean awaitWorkerStop(ExecutorService executor) {
        long deadline = System.nanoTime() + WORKER_STOP_TIMEOUT.toNanos();
        boolean interrupted = false;
        while (true) {
            try {
                if (!executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.warn("[BATCH] Worker did not stop within {}", WORKER_STOP_TIMEOUT);
                }
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
    }

    private void processQueue(BlockingQueue<PostingTask> queue, BatchExecution execution, AtomicBoolean cancelled) {
        PostingTask task;
        while (!isCancelled(cancelled) && (task = queue.poll()) != null) {
            rateLimiter.acquire();
            if (isCancelled(cancelled)) {
                return;
            }
            batchTaskProcessor.processTask(task, queue, execution);
        }
    }

    private boolean isCancelled(AtomicBoolean cancelled) {
        return cancelled.get() || Thread.currentThread().isInterrupted();
    }

    private String getDayOfWeekKr(LocalDate date) {
        return switch (date.getDayOfWeek()) {
            case MONDAY -> "mon";
            case TUESDAY -> "tue";
            case WEDNESDAY -> "wed";
            case THURSDAY -> "thu";
            case FRIDAY -> "fri";
            case SATURDAY -> "sat";
            case SUNDAY -> "sun";
        };
    }

    public record PostingTask(Long memberId, String memberNickname, LocalDate targetDate, String dayOfWeek) {}
}