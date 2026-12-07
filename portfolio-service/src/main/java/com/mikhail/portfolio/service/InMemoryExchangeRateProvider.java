package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Profile;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Фиксированные курсы только для явно выбранного тестового или демо-профиля.
 */
@Component
@Profile({"test", "ledger-demo"})
public class InMemoryExchangeRateProvider {

    private static final Map<Currency, BigDecimal> RATE_TO_RUB = Map.ofEntries(
            Map.entry(Currency.RUB, BigDecimal.ONE),
            Map.entry(Currency.USD, new BigDecimal("90.50")),
            Map.entry(Currency.EUR, new BigDecimal("99.50")),
            Map.entry(Currency.CNY, new BigDecimal("12.80")),
            Map.entry(Currency.GBP, new BigDecimal("116.00")),
            Map.entry(Currency.CHF, new BigDecimal("101.00")),
            Map.entry(Currency.JPY, new BigDecimal("0.60")),
            Map.entry(Currency.KZT, new BigDecimal("0.19")),
            Map.entry(Currency.TRY, new BigDecimal("2.60")),
            Map.entry(Currency.HKD, new BigDecimal("11.60")),
            Map.entry(Currency.BYN, new BigDecimal("28.50")),
            Map.entry(Currency.AMD, new BigDecimal("0.23")),
            Map.entry(Currency.KGS, new BigDecimal("1.04")),
            Map.entry(Currency.UZS, new BigDecimal("0.072")));

    BigDecimal rateToRub(Currency currency) {
        return RATE_TO_RUB.get(currency);
    }
}
