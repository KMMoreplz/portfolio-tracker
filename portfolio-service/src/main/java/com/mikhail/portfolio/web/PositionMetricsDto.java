package com.mikhail.portfolio.web;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.QuoteFreshness;

import com.mikhail.portfolio.service.ExchangeRateProvider;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** Оценка одной позиции в метриках портфеля. */
public record PositionMetricsDto(
        String ticker,
        String instrumentName,
        BigDecimal quantity,
        BigDecimal averagePrice,
        BigDecimal currentPrice,
        String priceSource,
        QuoteFreshness priceStatus,
        OffsetDateTime priceAsOf,
        OffsetDateTime priceCapturedAt,
        InstrumentIdentity marketInstrument,
        BondPrice bondPrice,
        Currency currency,
        BigDecimal value,
        BigDecimal cost,
        BigDecimal profit,
        BigDecimal profitPercent,
        BigDecimal weightPercent,
        BigDecimal valueInBase,
        BigDecimal costInBase,
        ExchangeRateProvider.FxLegs valuationFx
) {
}
