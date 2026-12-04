package com.jk.amazon2.posting.integration;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.posting.entity.Posting;
import com.jk.amazon2.posting.repository.PostingRepository;
import com.jk.amazon2.testsupport.IntegrationTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("[통합] Redis 없이 주간 통계 조회")
class WeeklyStatisticsWithoutRedisIntegrationTest extends IntegrationTestSupport {

    private static final LocalDate WEEK_START = LocalDate.of(2026, 6, 8);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MemberRepository memberRepository;

    @Autowired
    private PostingRepository postingRepository;

    private MockMvcTester mvc;

    @DynamicPropertySource
    static void redisWithoutServer(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "localhost");
        registry.add("spring.data.redis.port", WeeklyStatisticsWithoutRedisIntegrationTest::closedPort);
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @BeforeEach
    void setUp() {
        mvc = MockMvcTester.create(mockMvc);
    }

    @Test
    @DisplayName("[성공 케이스] - Redis에 연결할 수 없어도 주간 통계 API는 DB 값으로 200을 돌려준다")
    void weeklyStatisticsApiWorksWithoutRedis() {
        // given
        Member member = memberRepository.save(Member.of("no-redis-user", "no-redis-name", "TECH"));
        postingRepository.save(new Posting(member.getId(), WEEK_START, 1, 2, 3, 0, 0, 0, 0, "test"));

        // when
        var response = mvc.get().uri("/api/postings/weekly-statistics?weekStartDate=2026-06-08").exchange();

        // then
        assertThat(response).hasStatusOk();
        assertThat(response).bodyJson().extractingPath("$.totalPostingCount").asNumber().isEqualTo(6);
        assertThat(response).bodyJson().extractingPath("$.activeMemberCount").asNumber().isEqualTo(1);
    }
}
