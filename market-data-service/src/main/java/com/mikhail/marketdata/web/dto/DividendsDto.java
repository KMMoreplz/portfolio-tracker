package com.mikhail.marketdata.web.dto;

import java.util.List;

/** Ответ {@code GET /api/dividends/{ticker}}: предстоящие и прошедшие выплаты. */
public record DividendsDto(
        String ticker,
        String source,
        List<DividendDto> upcoming,
        List<DividendDto> past,
        boolean cutoffTimeAvailable,
        String cutoffCeilingReason
) {
    public DividendsDto(String ticker, String source, List<DividendDto> upcoming, List<DividendDto> past) {
        this(ticker, source, upcoming, past, false,
                "none".equals(source) ? "dividend_source_unavailable" : "source_lacks_intraday_cutoff");
    }
}
