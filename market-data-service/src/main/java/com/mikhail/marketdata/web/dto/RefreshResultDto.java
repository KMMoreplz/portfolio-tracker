package com.mikhail.marketdata.web.dto;

import com.mikhail.common.marketdata.VerifiedListing;

import java.util.List;

/** Результат {@code POST /api/refresh}: что обновилось и по каким тикерам источник был недоступен. */
public record RefreshResultDto(
        List<String> refreshed,
        List<String> failed,
        List<RouteResult> routeResults
) {
    public RefreshResultDto(List<String> refreshed, List<String> failed) {
        this(refreshed, failed, List.of());
    }

    public record RouteResult(VerifiedListing listing, boolean observed) {}
}
