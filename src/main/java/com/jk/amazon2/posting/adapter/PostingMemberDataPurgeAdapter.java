package com.jk.amazon2.posting.adapter;

import com.jk.amazon2.common.port.MemberDataPurgePort;
import com.jk.amazon2.posting.repository.MonthlyPostingSummaryRepository;
import com.jk.amazon2.posting.repository.PostingDeadLetterRepository;
import com.jk.amazon2.posting.repository.PostingErrorRepository;
import com.jk.amazon2.posting.repository.PostingRepository;
import com.jk.amazon2.posting.service.WeeklyPostingSummaryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class PostingMemberDataPurgeAdapter implements MemberDataPurgePort {

	private final PostingErrorRepository postingErrorRepository;
	private final PostingDeadLetterRepository postingDeadLetterRepository;
	private final MonthlyPostingSummaryRepository monthlyPostingSummaryRepository;
	private final PostingRepository postingRepository;
	private final WeeklyPostingSummaryService weeklyPostingSummaryService;

	@Override
	public void purgeByMemberId(Long memberId) {
		List<LocalDate> purgedWeeks = postingRepository.findDistinctWeekStartDatesByMemberId(memberId);
		postingErrorRepository.deleteAllByMemberId(memberId);
		postingDeadLetterRepository.deleteAllByMemberId(memberId);
		monthlyPostingSummaryRepository.deleteAllByMemberId(memberId);
		postingRepository.deleteAllByMemberId(memberId);
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				purgedWeeks.forEach(PostingMemberDataPurgeAdapter.this::refreshWeeklyStatistics);
			}
		});
	}

	private void refreshWeeklyStatistics(LocalDate weekStartDate) {
		try {
			weeklyPostingSummaryService.refreshSummary(weekStartDate);
		} catch (RuntimeException e) {
			log.warn("[POSTING] Weekly statistics cache refresh after member purge failed - weekStartDate={}", weekStartDate, e);
		}
	}
}
