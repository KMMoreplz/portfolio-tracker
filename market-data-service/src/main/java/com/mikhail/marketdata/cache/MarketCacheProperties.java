package com.mikhail.marketdata.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("market-data.cache")
public record MarketCacheProperties(
        @DefaultValue("") String redisUrl,
        @DefaultValue("default") String namespace,
        @DefaultValue("PT0.15S") Duration timeout,
        @DefaultValue("PT30S") Duration quoteTtl,
        @DefaultValue("PT5M") Duration metadataTtl,
        @DefaultValue("PT10M") Duration historyTtl,
        @DefaultValue("PT1H") Duration dividendTtl) {
    public MarketCacheProperties {
        if (redisUrl == null) redisUrl = "";
        if (!namespace.matches("[a-zA-Z0-9_-]{1,40}")) throw new IllegalArgumentException("Invalid market cache namespace");
        requireRange(timeout, Duration.ofSeconds(1));
        requireRange(quoteTtl, Duration.ofMinutes(5));
        requireRange(metadataTtl, Duration.ofHours(1));
        requireRange(historyTtl, Duration.ofHours(24));
        requireRange(dividendTtl, Duration.ofDays(1));
    }

    private static void requireRange(Duration value, Duration max) {
        if (value.compareTo(Duration.ofMillis(1)) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException("Market cache duration outside allowed bounds");
        }
    }
}
