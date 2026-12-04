package com.jk.amazon2.posting.service;

import com.jk.amazon2.posting.entity.Posting;
import com.jk.amazon2.posting.repository.PostingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.CacheConfig;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

@Service
@RequiredArgsConstructor
@CacheConfig(cacheNames = "statistics:weekly")
public class WeeklyPostingSummaryService {

    private final PostingRepository postingRepository;

    @Cacheable(key = "#weekStartDate.toString()")
    @Transactional(readOnly = true)
    public WeeklyPostingSummary getSummary(LocalDate weekStartDate) {
        return summarize(weekStartDate);
    }

    @CachePut(key = "#weekStartDate.toString()")
    @Transactional(readOnly = true)
    public WeeklyPostingSummary refreshSummary(LocalDate weekStartDate) {
        return summarize(weekStartDate);
    }

    private WeeklyPostingSummary summarize(LocalDate weekStartDate) {
        long totalPostingCount = 0;
        long activeMemberCount = 0;

        for (Posting p : postingRepository.findAllByWeekStartDate(weekStartDate)) {
            int memberTotal = nullToZero(p.getMon()) + nullToZero(p.getTue()) + nullToZero(p.getWed())
                            + nullToZero(p.getThu()) + nullToZero(p.getFri())
                            + nullToZero(p.getSat()) + nullToZero(p.getSun());
            if (memberTotal > 0) {
                activeMemberCount++;
                totalPostingCount += memberTotal;
            }
        }

        return new WeeklyPostingSummary(totalPostingCount, activeMemberCount);
    }

    private int nullToZero(Integer value) {
        return value != null ? value : 0;
    }
}
