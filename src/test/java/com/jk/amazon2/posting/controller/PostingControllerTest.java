package com.jk.amazon2.posting.controller;

import com.jk.amazon2.common.exception.ApiControllerAdvice;
import com.jk.amazon2.posting.exception.BatchAlreadyRunningException;
import com.jk.amazon2.posting.service.BatchService;
import com.jk.amazon2.posting.service.PostingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
class PostingControllerTest {

    @Mock
    private PostingService postingService;

    @Mock
    private BatchService batchService;

    private MockMvcTester mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcTester.create(MockMvcBuilders
                .standaloneSetup(new PostingController(postingService, batchService))
                .setControllerAdvice(new ApiControllerAdvice())
                .build());
    }

    @DisplayName("POST /batch - 이미 실행 중인 배치가 있으면 거절 [409 Conflict]")
    @Test
    void executeBatch_returnsConflictWhenBatchAlreadyRunning() {
        // given
        LocalDate startDate = LocalDate.of(2026, 6, 1);
        LocalDate endDate = LocalDate.of(2026, 6, 7);
        given(batchService.executeBatch(startDate, endDate, "MANUAL")).willThrow(new BatchAlreadyRunningException());

        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2026-06-01\",\"endDate\":\"2026-06-07\"}"))
                .hasStatus(HttpStatus.CONFLICT)
                .bodyJson()
                .extractingPath("$.code")
                .isEqualTo("BATCH_ALREADY_RUNNING");
    }

    @DisplayName("POST /batch - 시작일부터 종료일까지 31일이면 배치를 실행 [202 Accepted]")
    @Test
    void executeBatch_acceptsThirtyOneDayPeriod() {
        // given
        LocalDate startDate = LocalDate.of(2026, 6, 1);
        LocalDate endDate = LocalDate.of(2026, 7, 1);
        given(batchService.executeBatch(startDate, endDate, "MANUAL")).willReturn(1L);
        given(batchService.findExecutionStatus(1L)).willReturn(Optional.of("COMPLETED"));

        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2026-06-01\",\"endDate\":\"2026-07-01\"}"))
                .hasStatus(HttpStatus.ACCEPTED)
                .bodyJson()
                .extractingPath("$.batchExecutionId")
                .isEqualTo(1);
    }

    @DisplayName("POST /batch - 기간이 32일이면 배치를 실행하지 않고 거절 [400 Bad Request]")
    @Test
    void executeBatch_rejectsThirtyTwoDayPeriod() {
        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2026-06-01\",\"endDate\":\"2026-07-02\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.code")
                .isEqualTo("INVALID_BATCH_PERIOD");
        then(batchService).shouldHaveNoInteractions();
    }

    @DisplayName("POST /batch - 시작일이 종료일보다 늦으면 배치를 실행하지 않고 거절 [400 Bad Request]")
    @Test
    void executeBatch_rejectsStartDateAfterEndDate() {
        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2026-06-07\",\"endDate\":\"2026-06-01\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.code")
                .isEqualTo("INVALID_BATCH_PERIOD");
        then(batchService).shouldHaveNoInteractions();
    }

    @DisplayName("POST /batch - 시작일이 없으면 배치를 실행하지 않고 거절 [400 Bad Request]")
    @Test
    void executeBatch_rejectsMissingStartDate() {
        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"endDate\":\"2026-06-07\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.code")
                .isEqualTo("INVALID_INPUT");
        then(batchService).shouldHaveNoInteractions();
    }

    @DisplayName("POST /batch - 종료일이 없으면 배치를 실행하지 않고 거절 [400 Bad Request]")
    @Test
    void executeBatch_rejectsMissingEndDate() {
        // when & then
        assertThat(mvc.post().uri("/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2026-06-01\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.code")
                .isEqualTo("INVALID_INPUT");
        then(batchService).shouldHaveNoInteractions();
    }
}
