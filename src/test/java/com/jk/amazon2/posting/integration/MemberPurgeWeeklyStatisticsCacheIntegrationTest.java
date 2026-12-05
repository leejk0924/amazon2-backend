package com.jk.amazon2.posting.integration;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.member.service.MemberService;
import com.jk.amazon2.posting.dto.WeeklyStatisticsResponse;
import com.jk.amazon2.posting.service.NaverBlogScraper;
import com.jk.amazon2.posting.service.PostingService;
import com.jk.amazon2.posting.service.RateLimiterPort;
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

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@Import({TestContainerConfig.class, TestRedisContainerConfig.class})
@DisplayName("[통합] 회원 영구 삭제 후 주간 통계 캐시 갱신")
class MemberPurgeWeeklyStatisticsCacheIntegrationTest {

    private static final LocalDate WEEK_START = LocalDate.of(2026, 6, 8);
    private static final String CACHE_KEY = "statistics:weekly:2026-06-08";

    @Autowired
    private MemberService memberService;

    @Autowired
    private PostingService postingService;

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
    @DisplayName("[성공 케이스] - 캐시된 주에 포스팅이 있는 유일한 회원을 영구 삭제하면 다음 조회의 포스팅 합계와 활동 회원 수가 0이다")
    void hardDeleteOfOnlyPostingMemberRefreshesCachedWeek() {
        // given
        Member member = memberRepository.save(Member.of("purge-user", "purge-name", "TECH"));
        postingService.savePosting(member.getId(), WEEK_START, 1, 2, 0, 0, 0, 0, 0, "admin");
        assertThat(statisticsService.getWeeklyStatistics(WEEK_START).totalPostingCount()).isEqualTo(3L);
        assertThat(redisTemplate.opsForValue().get(CACHE_KEY)).isEqualTo(new WeeklyPostingSummary(3L, 1L));
        memberService.delete("purge-user");

        // when
        memberService.hardDelete("purge-user");

        // then
        WeeklyStatisticsResponse afterPurge = statisticsService.getWeeklyStatistics(WEEK_START);
        assertThat(afterPurge.totalPostingCount()).isZero();
        assertThat(afterPurge.activeMemberCount()).isZero();
    }
}
