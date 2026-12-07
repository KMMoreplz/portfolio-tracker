package com.mikhail.marketdata.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("market-data.quote-freshness")
public record QuoteFreshnessProperties(Duration freshFor, Duration maxAge) {
    public QuoteFreshnessProperties {
        if (freshFor == null || maxAge == null || freshFor.isNegative() || freshFor.isZero()
                || maxAge.compareTo(freshFor) < 0 || maxAge.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("Expected 0 < quote fresh-for <= max-age <= 30 days");
        }
    }
}
