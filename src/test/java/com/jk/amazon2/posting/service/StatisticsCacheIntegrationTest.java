package com.jk.amazon2.posting.service;

import com.jk.amazon2.config.CacheConfig;
import com.jk.amazon2.config.RedisConfig;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.posting.dto.WeeklyStatisticsResponse;
import com.jk.amazon2.posting.entity.Posting;
import com.jk.amazon2.posting.repository.MonthlyPostingSummaryRepository;
import com.jk.amazon2.posting.repository.PostingRepository;
import com.jk.amazon2.testsupport.TestRedisContainerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.test.autoconfigure.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

@Tag("integration")
@DataRedisTest
@Import({RedisConfig.class, CacheConfig.class, StatisticsService.class, WeeklyPostingSummaryService.class,
        TestRedisContainerConfig.class})
@DisplayName("[통합] 주간 통계 Redis 캐시")
class StatisticsCacheIntegrationTest {

    private static final LocalDate WEEK_START = LocalDate.of(2025, 1, 6);
    private static final String CACHE_KEY = "statistics:weekly:2025-01-06";
    private static final Duration FOURTEEN_DAYS = Duration.ofDays(14);

    @Autowired
    private StatisticsService statisticsService;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @MockitoBean
    private PostingRepository postingRepository;

    @MockitoBean
    private MemberRepository memberRepository;

    @MockitoBean
    private MonthlyPostingSummaryRepository monthlyPostingSummaryRepository;

    @BeforeEach
    void setUp() {
        redisTemplate.delete(CACHE_KEY);
        given(memberRepository.countByDeletedFalse()).willReturn(3L);
        given(postingRepository.findAllByWeekStartDate(WEEK_START)).willReturn(List.of(
                new Posting(1L, WEEK_START, 1, 2, 0, 0, 0, 0, 0, "test")));
    }

    @Test
    @DisplayName("[성공 케이스] - 같은 주를 두 번 조회하면 두 번째는 포스팅 집계를 DB에서 다시 하지 않고 같은 값을 돌려준다")
    void secondCallIsServedFromCache() {
        // given
        WeeklyStatisticsResponse first = statisticsService.getWeeklyStatistics(WEEK_START);

        // when
        WeeklyStatisticsResponse second = statisticsService.getWeeklyStatistics(WEEK_START);

        // then
        assertThat(second).isEqualTo(first)
                .isEqualTo(new WeeklyStatisticsResponse(WEEK_START, 3L, 3L, 1L, 3.0));
        then(postingRepository).should(times(1)).findAllByWeekStartDate(WEEK_START);
    }

    @Test
    @DisplayName("[성공 케이스] - 과거 주를 캐시한 뒤 회원이 늘면 재조회의 전체 회원 수는 늘고 포스팅 집계는 캐시에서 온다")
    void totalMemberCountReflectsCurrentMembersAfterCaching() {
        // given
        given(memberRepository.countByDeletedFalse()).willReturn(1L, 2L);
        WeeklyStatisticsResponse cached = statisticsService.getWeeklyStatistics(WEEK_START);

        // when
        WeeklyStatisticsResponse afterMemberAdded = statisticsService.getWeeklyStatistics(WEEK_START);

        // then
        assertThat(cached).isEqualTo(new WeeklyStatisticsResponse(WEEK_START, 3L, 1L, 1L, 3.0));
        assertThat(afterMemberAdded).isEqualTo(new WeeklyStatisticsResponse(WEEK_START, 3L, 2L, 1L, 3.0));
        then(postingRepository).should(times(1)).findAllByWeekStartDate(WEEK_START);
    }

    @Test
    @DisplayName("[성공 케이스] - 조회 결과는 statistics:weekly:{weekStartDate} 키에 TTL 14일로 저장된다")
    void storesEntryUnderWeeklyKeyWithFourteenDayTtl() {
        // when
        statisticsService.getWeeklyStatistics(WEEK_START);

        // then
        Long ttlSeconds = redisTemplate.getExpire(CACHE_KEY, TimeUnit.SECONDS);
        assertThat(ttlSeconds).isBetween(FOURTEEN_DAYS.minusMinutes(1).toSeconds(), FOURTEEN_DAYS.toSeconds());
        assertThat(redisTemplate.opsForValue().get(CACHE_KEY))
                .isEqualTo(new WeeklyPostingSummary(3L, 1L));
    }

    @Test
    @DisplayName("[성공 케이스] - 캐시에서 조회하면 남은 TTL이 다시 14일로 늘어난다")
    void cacheHitResetsTtl() {
        // given
        statisticsService.getWeeklyStatistics(WEEK_START);
        redisTemplate.expire(CACHE_KEY, Duration.ofMinutes(1));

        // when
        statisticsService.getWeeklyStatistics(WEEK_START);

        // then
        Long ttlSeconds = redisTemplate.getExpire(CACHE_KEY, TimeUnit.SECONDS);
        assertThat(ttlSeconds).isGreaterThan(FOURTEEN_DAYS.minusMinutes(1).toSeconds());
        then(postingRepository).should(times(1)).findAllByWeekStartDate(WEEK_START);
    }

}
