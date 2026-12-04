package com.jk.amazon2.posting.repository;

import com.jk.amazon2.posting.entity.BatchExecution;
import com.jk.amazon2.testsupport.RepositoryTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("BatchExecutionRepository 통합 테스트")
class BatchExecutionRepositoryTest extends RepositoryTestSupport {

    @Autowired
    private BatchExecutionRepository batchExecutionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        batchExecutionRepository.deleteAllInBatch();
    }

    private void insertExecution(String status, LocalDateTime startedAt, LocalDateTime completedAt) {
        jdbcTemplate.update(
                "INSERT INTO batch_execution (batch_type, start_date, end_date, total_count, success_count, " +
                        "retry_count, failed_count, status, started_at, completed_at) " +
                        "VALUES ('SCHEDULED', ?, ?, 0, 0, 0, 0, ?, ?, ?)",
                startedAt.toLocalDate().minusWeeks(1), startedAt.toLocalDate().minusDays(1),
                status, startedAt, completedAt
        );
    }

    @Nested
    @DisplayName("findLatestFinishedExecution 메서드 테스트")
    class FindLatestFinishedExecution {

        @Test
        @DisplayName("가장 최근 실행이 진행 중이면 건너뛰고 그 이전에 끝난 실행을 반환한다 [success]")
        void skipsInProgressExecution() {
            // given
            LocalDateTime completedAt = LocalDateTime.of(2026, 7, 6, 0, 4, 32);
            insertExecution("COMPLETED", LocalDateTime.of(2026, 7, 6, 0, 0), completedAt);
            insertExecution("IN_PROGRESS", LocalDateTime.of(2026, 7, 13, 0, 0), null);

            // when
            Optional<BatchExecution> result = batchExecutionRepository.findLatestFinishedExecution();

            // then
            assertThat(result).hasValueSatisfying(execution -> {
                assertThat(execution.getStatus()).isEqualTo("COMPLETED");
                assertThat(execution.getCompletedAt()).isEqualTo(completedAt);
            });
        }

        @Test
        @DisplayName("완료 뒤에 실패한 실행이 있으면 실패한 실행을 반환한다 [success]")
        void returnsLatestFailedExecution() {
            // given
            insertExecution("COMPLETED", LocalDateTime.of(2026, 6, 29, 0, 0), LocalDateTime.of(2026, 6, 29, 0, 5));
            insertExecution("FAILED", LocalDateTime.of(2026, 7, 6, 0, 0), LocalDateTime.of(2026, 7, 6, 0, 30));

            // when
            Optional<BatchExecution> result = batchExecutionRepository.findLatestFinishedExecution();

            // then
            assertThat(result).hasValueSatisfying(execution ->
                    assertThat(execution.getStatus()).isEqualTo("FAILED"));
        }

        @Test
        @DisplayName("진행 중인 실행만 있으면 빈 값을 반환한다 [success]")
        void returnsEmptyWhenOnlyInProgress() {
            // given
            insertExecution("IN_PROGRESS", LocalDateTime.of(2026, 7, 13, 0, 0), null);

            // when
            Optional<BatchExecution> result = batchExecutionRepository.findLatestFinishedExecution();

            // then
            assertThat(result).isEmpty();
        }
    }
}
