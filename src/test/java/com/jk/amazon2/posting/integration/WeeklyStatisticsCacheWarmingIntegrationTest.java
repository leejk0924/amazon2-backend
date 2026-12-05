package com.jk.amazon2.posting.integration;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.posting.dto.WeeklyStatisticsResponse;
import com.jk.amazon2.posting.service.BatchService;
import com.jk.amazon2.posting.service.NaverBlogScraper;
import com.jk.amazon2.posting.service.RateLimiterPort;
import com.jk.amazon2.posting.service.ScrapingResult;
import com.jk.amazon2.posting.service.StatisticsService;
import com.jk.amazon2.posting.service.WeeklyPostingSummary;
import com.jk.amazon2.testsupport.TestContainerConfig;
import com.jk.amazon2.testsupport.TestRedisContainerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@Tag("integration")
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@Import({TestContainerConfig.class, TestRedisContainerConfig.class})
@DisplayName("[통합] 배치 완료 후 주간 통계 캐시 워밍")
class WeeklyStatisticsCacheWarmingIntegrationTest {

    private static final LocalDate WEEK_START = LocalDate.of(2026, 6, 8);
    private static final String CACHE_KEY = "statistics:weekly:2026-06-08";
    private static final Duration FOURTEEN_DAYS = Duration.ofDays(14);

    @Autowired
    private BatchService batchService;

    @Autowired
    private StatisticsService statisticsService;

    @Autowired
    private MemberRepository memberRepository;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private NaverBlogScraper scraper;

    @MockitoBean
    private RateLimiterPort rateLimiter;

    @BeforeEach
    void setUp() {
        given(scraper.scrapePostingCount(any(), any())).willReturn(new ScrapingResult.Success<>(5));
        jdbcTemplate.execute("SET FOREIGN_KEY_CHECKS=0");
        jdbcTemplate.execute("TRUNCATE TABLE posting_error");
        jdbcTemplate.execute("TRUNCATE TABLE posting_dead_letter");
        jdbcTemplate.execute("TRUNCATE TABLE monthly_posting_summary");
        jdbcTemplate.execute("TRUNCATE TABLE posting");
        jdbcTemplate.execute("TRUNCATE TABLE batch_execution");
        jdbcTemplate.execute("TRUNCATE TABLE member");
        jdbcTemplate.execute("SET FOREIGN_KEY_CHECKS=1");
        redisTemplate.delete(CACHE_KEY);
    }

    @Test
    @DisplayName("[성공 케이스] - 배치가 완료되면 남아 있던 수집 주 캐시를 배치 결과로 덮어쓰고 TTL을 14일로 둔다")
    void completedBatchOverwritesWeeklyCacheWithNewValue() {
        // given
        memberRepository.save(Member.of("cache-user", "cache-name", "TECH"));
        WeeklyStatisticsResponse beforeBatch = statisticsService.getWeeklyStatistics(WEEK_START);
        assertThat(beforeBatch.totalPostingCount()).isZero();
        assertThat(redisTemplate.opsForValue().get(CACHE_KEY)).isEqualTo(new WeeklyPostingSummary(0L, 0L));
        redisTemplate.expire(CACHE_KEY, Duration.ofMinutes(1));

        // when
        batchService.executeBatch(LocalDate.of(2026, 6, 9), LocalDate.of(2026, 6, 9), "TEST");

        // then
        assertThat(redisTemplate.opsForValue().get(CACHE_KEY)).isEqualTo(new WeeklyPostingSummary(5L, 1L));
        assertThat(redisTemplate.getExpire(CACHE_KEY, TimeUnit.SECONDS))
                .isGreaterThan(FOURTEEN_DAYS.minusMinutes(1).toSeconds());
        assertThat(statisticsService.getWeeklyStatistics(WEEK_START))
                .isEqualTo(new WeeklyStatisticsResponse(WEEK_START, 5L, 1L, 1L, 5.0));
    }

    @Test
    @DisplayName("[실패 케이스] - 일부 포스팅을 저장한 뒤 배치가 FAILED로 끝나도 수집 주 캐시를 DB에 반영된 값으로 덮어쓴다")
    void failedBatchOverwritesWeeklyCacheWithPartiallySavedValue() {
        // given
        memberRepository.save(Member.of("cache-user", "cache-name", "TECH"));
        memberRepository.save(Member.of("fail-user", "fail-name", "TECH"));
        given(scraper.scrapePostingCount(any(), any()))
                .willReturn(new ScrapingResult.Success<>(5))
                .willThrow(new IllegalStateException("수집 실패"));
        statisticsService.getWeeklyStatistics(WEEK_START);
        assertThat(redisTemplate.opsForValue().get(CACHE_KEY)).isEqualTo(new WeeklyPostingSummary(0L, 0L));

        // when
        Long executionId = batchService.executeBatch(LocalDate.of(2026, 6, 9), LocalDate.of(2026, 6, 9), "TEST");

        // then
        assertThat(batchService.findExecutionStatus(executionId)).contains("FAILED");
        assertThat(statisticsService.getWeeklyStatistics(WEEK_START))
                .isEqualTo(new WeeklyStatisticsResponse(WEEK_START, 5L, 2L, 1L, 5.0));
    }
}
