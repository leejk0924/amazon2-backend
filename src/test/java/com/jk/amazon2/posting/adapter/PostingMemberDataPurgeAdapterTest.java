package com.jk.amazon2.posting.adapter;

import com.jk.amazon2.posting.repository.MonthlyPostingSummaryRepository;
import com.jk.amazon2.posting.repository.PostingDeadLetterRepository;
import com.jk.amazon2.posting.repository.PostingErrorRepository;
import com.jk.amazon2.posting.repository.PostingRepository;
import com.jk.amazon2.posting.service.WeeklyPostingSummaryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

class PostingMemberDataPurgeAdapterTest {

    private static final Long MEMBER_ID = 1L;
    private static final LocalDate FIRST_WEEK = LocalDate.of(2026, 6, 1);
    private static final LocalDate SECOND_WEEK = LocalDate.of(2026, 6, 8);

    @Mock
    private PostingErrorRepository postingErrorRepository;

    @Mock
    private PostingDeadLetterRepository postingDeadLetterRepository;

    @Mock
    private MonthlyPostingSummaryRepository monthlyPostingSummaryRepository;

    @Mock
    private PostingRepository postingRepository;

    @Mock
    private WeeklyPostingSummaryService weeklyPostingSummaryService;

    private PostingMemberDataPurgeAdapter adapter;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        adapter = new PostingMemberDataPurgeAdapter(postingErrorRepository, postingDeadLetterRepository,
                monthlyPostingSummaryRepository, postingRepository, weeklyPostingSummaryService);
        given(postingRepository.findDistinctWeekStartDatesByMemberId(MEMBER_ID)).willReturn(List.of(FIRST_WEEK, SECOND_WEEK));
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    @DisplayName("커밋 전에는 주간 집계 캐시를 건드리지 않고, 커밋 후 회원 포스팅이 있던 주마다 다시 계산한다")
    void purgeByMemberId_refreshesPurgedWeeksOnlyAfterCommit() {
        // given
        adapter.purgeByMemberId(MEMBER_ID);
        then(weeklyPostingSummaryService).shouldHaveNoInteractions();

        // when
        TransactionSynchronizationUtils.triggerAfterCommit();

        // then
        then(weeklyPostingSummaryService).should().refreshSummary(FIRST_WEEK);
        then(weeklyPostingSummaryService).should().refreshSummary(SECOND_WEEK);
    }

    @Test
    @DisplayName("한 주의 캐시 갱신이 실패해도 예외를 던지지 않고 나머지 주를 갱신한다")
    void purgeByMemberId_continuesWhenOneWeekRefreshFails() {
        // given
        given(weeklyPostingSummaryService.refreshSummary(FIRST_WEEK)).willThrow(new IllegalStateException("캐시 갱신 실패"));
        adapter.purgeByMemberId(MEMBER_ID);

        // when
        Throwable thrown = catchThrowable(TransactionSynchronizationUtils::triggerAfterCommit);

        // then
        assertThat(thrown).isNull();
        then(weeklyPostingSummaryService).should().refreshSummary(SECOND_WEEK);
    }
}
