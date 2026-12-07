package com.mikhail.portfolio.marketdata;

import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/** Дневная свеча из market-data-service (GET /api/quotes/{ticker}/history). */
public record MarketDataCandle(
        LocalDate date,
        BigDecimal open,
        BigDecimal high,
        BigDecimal low,
        BigDecimal close,
        Long volume,
        String currency,
        String source,
        InstrumentIdentity instrument,
        BondPrice bondPrice,
        Instant observedAt,
        BigDecimal valuationPrice
) {
}
