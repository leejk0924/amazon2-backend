package com.jk.amazon2.posting.integration;

import com.jk.amazon2.member.entity.Member;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.posting.service.BatchService;
import com.jk.amazon2.posting.service.BatchTaskProcessor;
import com.jk.amazon2.posting.service.RateLimiterPort;
import com.jk.amazon2.testsupport.IntegrationTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;

@DisplayName("수동 배치 실행 API 통합 테스트")
class PostingBatchApiIntegrationTest extends IntegrationTestSupport {

    private static final String ONE_DAY_REQUEST = "{\"startDate\":\"2026-06-09\",\"endDate\":\"2026-06-09\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MemberRepository memberRepository;

    @MockitoBean
    private BatchTaskProcessor batchTaskProcessor;

    @MockitoBean
    private RateLimiterPort rateLimiter;

    private MockMvcTester mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcTester.create(mockMvc);
        memberRepository.save(Member.of("test-user", "test-name", "TECH"));
    }

    @Test
    @DisplayName("POST /batch - 모든 작업을 처리하면 응답 status가 COMPLETED [202 Accepted]")
    void executeBatch_respondsCompletedWhenBatchCompletes() {
        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content(ONE_DAY_REQUEST))
                .hasStatus(HttpStatus.ACCEPTED)
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("COMPLETED");
    }

    @Nested
    @TestPropertySource(properties = "batch.max-duration=PT1S")
    @DisplayName("실행 시간 상한이 1초일 때")
    class WithShortMaxDuration {

        @Test
        @Timeout(30)
        @DisplayName("POST /batch - 실행 시간 상한을 넘겨 FAILED로 끝나면 응답 status가 FAILED [202 Accepted]")
        void executeBatch_respondsFailedWhenMaxDurationExceeded() {
            // given
            willAnswer(invocation -> {
                BatchService.PostingTask task = invocation.getArgument(0);
                BlockingQueue<BatchService.PostingTask> queue = invocation.getArgument(1);
                queue.offer(task);
                return null;
            }).given(batchTaskProcessor).processTask(any(), any(), any());

            // when & then
            assertThat(mvc.post().uri("/batch")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(ONE_DAY_REQUEST))
                    .hasStatus(HttpStatus.ACCEPTED)
                    .bodyJson()
                    .extractingPath("$.status")
                    .isEqualTo("FAILED");
        }
    }
}
