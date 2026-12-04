package com.jk.amazon2.posting.dto;

import com.jk.amazon2.posting.exception.PostingErrorCode;
import com.jk.amazon2.posting.exception.PostingException;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

public record BatchRequest(
    @NotNull(message = "시작일은 필수 입니다.")
    LocalDate startDate,
    @NotNull(message = "종료일은 필수 입니다.")
    LocalDate endDate
) {
    private static final long MAX_PERIOD_DAYS = 31;

    public void validatePeriod() {
        if (startDate.isAfter(endDate) || ChronoUnit.DAYS.between(startDate, endDate) + 1 > MAX_PERIOD_DAYS) {
            throw new PostingException(PostingErrorCode.INVALID_BATCH_PERIOD);
        }
    }
}
