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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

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
}
