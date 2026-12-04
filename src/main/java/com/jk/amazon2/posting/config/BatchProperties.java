package com.jk.amazon2.posting.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "batch")
public record BatchProperties(@DefaultValue("PT2H") Duration maxDuration) {
}
