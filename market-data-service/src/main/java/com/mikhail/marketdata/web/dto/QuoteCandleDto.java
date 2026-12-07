package com.mikhail.marketdata.web.dto;

import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.BondPrice;
import java.time.Instant;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Дневная свеча в ответе API. */
public record QuoteCandleDto(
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

    public static QuoteCandleDto from(QuoteCandle candle) {
        return new QuoteCandleDto(
                candle.date(),
                candle.open(),
                candle.high(),
                candle.low(),
                candle.close(),
                candle.volume(), candle.currency(), candle.source(), candle.instrument(), candle.bondPrice(),
                candle.observedAt(), candle.valuationPrice());
    }
}
