package com.jk.amazon2.posting.repository;

import com.jk.amazon2.testsupport.RepositoryTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PostingRepository 통합 테스트")
class PostingRepositoryTest extends RepositoryTestSupport {

    @Autowired
    private PostingRepository postingRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final LocalDate WEEK_START_DATE = LocalDate.of(2026, 7, 6);

    @BeforeEach
    void setUp() {
        postingRepository.deleteAllInBatch();
    }

    private void insertPosting(Long memberId, LocalDate weekStartDate, Integer... days) {
        jdbcTemplate.update(
                "INSERT INTO posting (member_id, week_start_date, mon, tue, wed, thu, fri, sat, sun, " +
                        "created_at, created_by, updated_at, updated_by) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), 'test', NOW(), 'test')",
                memberId, weekStartDate, days[0], days[1], days[2], days[3], days[4], days[5], days[6]
        );
    }

    @Nested
    @DisplayName("sumTotalByWeekStartDate 메서드 테스트")
    class SumTotalByWeekStartDate {

        @Test
        @DisplayName("해당 주의 모든 회원 요일별 포스팅 수를 null은 0으로 보고 더한다 [success]")
        void sumsAllDaysOfWeek() {
            // given
            insertPosting(1L, WEEK_START_DATE, 1, null, 0, 0, 0, 0, 2);
            insertPosting(2L, WEEK_START_DATE, null, null, 4, null, null, null, null);
            insertPosting(1L, WEEK_START_DATE.plusWeeks(1), 10, 0, 0, 0, 0, 0, 0);

            // when
            long total = postingRepository.sumTotalByWeekStartDate(WEEK_START_DATE);

            // then
            assertThat(total).isEqualTo(7L);
        }

        @Test
        @DisplayName("해당 주의 포스팅이 없으면 0을 반환한다 [success]")
        void returnsZeroWhenNoPosting() {
            // given
            insertPosting(1L, WEEK_START_DATE.plusWeeks(1), 10, 0, 0, 0, 0, 0, 0);

            // when
            long total = postingRepository.sumTotalByWeekStartDate(WEEK_START_DATE);

            // then
            assertThat(total).isZero();
        }
    }
}
