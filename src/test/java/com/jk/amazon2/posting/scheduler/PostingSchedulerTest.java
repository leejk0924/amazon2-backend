package com.jk.amazon2.posting.scheduler;

import com.jk.amazon2.posting.exception.BatchAlreadyRunningException;
import com.jk.amazon2.posting.service.BatchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(OutputCaptureExtension.class)
class PostingSchedulerTest {

    private static final Long EXECUTION_ID = 1L;
    private static final Instant KST_MONDAY_MIDNIGHT = Instant.parse("2026-11-29T15:00:00Z");

    @Mock
    private BatchService batchService;

    private PostingScheduler postingScheduler;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        postingScheduler = new PostingScheduler(batchService, Clock.fixed(KST_MONDAY_MIDNIGHT, ZoneOffset.UTC));
        given(batchService.executeBatch(any(), any(), eq("SCHEDULED"))).willReturn(EXECUTION_ID);
    }

    @Test
    @DisplayName("시계가 UTC여도 한국 시간 월요일 00:00 정기 배치는 직전 주 월요일부터 일요일까지 수집한다")
    void scheduleWeeklyBatch_collectsPreviousSeoulWeekWhenClockIsUtc() {
        // given
        given(batchService.findExecutionStatus(EXECUTION_ID)).willReturn(Optional.of("COMPLETED"));

        // when
        postingScheduler.scheduleWeeklyBatch();

        // then
        then(batchService).should().executeBatch(LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 29), "SCHEDULED");
    }

    @Test
    @DisplayName("정기 배치가 COMPLETED로 끝나면 성공 로그를 남긴다")
    void scheduleWeeklyBatch_logsSuccessWhenCompleted(CapturedOutput output) {
        // given
        given(batchService.findExecutionStatus(EXECUTION_ID)).willReturn(Optional.of("COMPLETED"));

        // when
        postingScheduler.scheduleWeeklyBatch();

        // then
        assertThat(output).contains("Weekly batch completed successfully");
    }

    @Test
    @DisplayName("정기 배치가 FAILED로 끝나면 성공 로그 대신 실패 로그를 남긴다")
    void scheduleWeeklyBatch_logsFailureWhenFailed(CapturedOutput output) {
        // given
        given(batchService.findExecutionStatus(EXECUTION_ID)).willReturn(Optional.of("FAILED"));

        // when
        postingScheduler.scheduleWeeklyBatch();

        // then
        assertThat(output)
                .doesNotContain("Weekly batch completed successfully")
                .contains("Weekly batch did not complete")
                .contains("status=FAILED");
    }

    @Test
    @DisplayName("다른 배치가 실행 중이면 정기 배치를 건너뛰고 경고 로그를 남긴다")
    void scheduleWeeklyBatch_skipsWithWarningWhenBatchAlreadyRunning(CapturedOutput output) {
        // given
        given(batchService.executeBatch(any(), any(), eq("SCHEDULED"))).willThrow(new BatchAlreadyRunningException());

        // when
        postingScheduler.scheduleWeeklyBatch();

        // then
        assertThat(output)
                .contains("WARN")
                .contains("Weekly batch skipped - another batch is already running")
                .doesNotContain("Weekly batch failed");
    }
}
