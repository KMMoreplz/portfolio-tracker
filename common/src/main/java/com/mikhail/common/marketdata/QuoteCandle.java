package com.mikhail.common.marketdata;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Дневная свеча.
 *
 * @param date   дата торгов (UTC)
 * @param open   цена открытия
 * @param high   максимум
 * @param low    минимум
 * @param close  цена закрытия
 * @param volume исходный объём поставщика; источник определяет единицу
 */
public record QuoteCandle(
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
        java.time.Instant observedAt
) {
    /** Для облигации это наблюдение внутри дня, а не цена закрытия. */
    public BigDecimal valuationPrice() {
        return bondPrice == null ? close : bondPrice.dirtyPrice();
    }
}
