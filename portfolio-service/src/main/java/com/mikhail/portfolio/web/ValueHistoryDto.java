package com.mikhail.portfolio.web;

import com.mikhail.common.domain.Currency;

import java.util.List;

/**
 * История стоимости портфеля по дням для графика на дашборде.
 *
 * @param priceSource market-data — есть рыночные наблюдения; no-market-data — нет пригодных цен;
 *                    no-data — нет позиций и операций. Пробелы указаны у каждой точки.
 */
public record ValueHistoryDto(
        Long portfolioId,
        Currency baseCurrency,
        String priceSource,
        List<ValueHistoryPointDto> points
) {
}
