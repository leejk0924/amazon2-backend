package com.jk.amazon2.posting.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "batch")
public record BatchProperties(@DefaultValue("PT2H") Duration maxDuration) {

    private static final Duration MIN_MILLIS_DURATION = Duration.ofMillis(1);
    private static final Duration MAX_MILLIS_DURATION = Duration.ofMillis(Long.MAX_VALUE);

    public BatchProperties {
        if (maxDuration.compareTo(MIN_MILLIS_DURATION) < 0 || maxDuration.compareTo(MAX_MILLIS_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "batch.max-duration은 1밀리초 이상이고 밀리초로 표현할 수 있어야 합니다: " + maxDuration);
        }
    }
}
