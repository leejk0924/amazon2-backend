package com.jk.amazon2.posting.adapter;

import com.jk.amazon2.common.port.MemberDataPurgePort;
import com.jk.amazon2.posting.repository.MonthlyPostingSummaryRepository;
import com.jk.amazon2.posting.repository.PostingDeadLetterRepository;
import com.jk.amazon2.posting.repository.PostingErrorRepository;
import com.jk.amazon2.posting.repository.PostingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PostingMemberDataPurgeAdapter implements MemberDataPurgePort {

	private final PostingErrorRepository postingErrorRepository;
	private final PostingDeadLetterRepository postingDeadLetterRepository;
	private final MonthlyPostingSummaryRepository monthlyPostingSummaryRepository;
	private final PostingRepository postingRepository;

	@Override
	public void purgeByMemberId(Long memberId) {
		postingErrorRepository.deleteAllByMemberId(memberId);
		postingDeadLetterRepository.deleteAllByMemberId(memberId);
		monthlyPostingSummaryRepository.deleteAllByMemberId(memberId);
		postingRepository.deleteAllByMemberId(memberId);
	}
}
