package com.jk.amazon2.posting.dto;

import java.time.LocalDateTime;

public record CrawlStatusResponse(
    Status status,
    LocalDateTime lastCollectedAt,
    long weeklyPostingCount
) {
    public enum Status {
        GREEN,
        YELLOW,
        RED
    }
}
