package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
public class ExchangeRateProvider {
    private static final LocalDate EARLIEST = LocalDate.of(1998, 1, 1);
    private final MarketDataClient market;
    private final Optional<InMemoryExchangeRateProvider> testRates;

    public ExchangeRateProvider(MarketDataClient market, Optional<InMemoryExchangeRateProvider> testRates) {
        this.market = market;
        this.testRates = testRates;
    }

    public Book load(Set<LocalDate> dates, Collection<Currency> currencies, Currency target) {
        var needed = new HashSet<>(currencies);
        needed.remove(target);
        if (needed.isEmpty()) return new Book(Map.of(), null);
        needed.add(target);
        needed.remove(Currency.RUB);
        if (!market.isConfigured()) return new Book(Map.of(), testRates.orElse(null));
        var today = LocalDate.now(MarketCalendar.MOSCOW);
        var validDays = dates.stream().filter(day -> !day.isBefore(EARLIEST) && !day.isAfter(today))
                .sorted(java.util.Comparator.reverseOrder()).toList();
        var rates = new HashMap<Key, FxRate>();
        var duplicates = new HashSet<Key>();
        for (int offset = 0; offset < validDays.size(); offset += 366) {
            var batch = Set.copyOf(validDays.subList(offset, Math.min(offset + 366, validDays.size())));
            for (FxRate rate : market.exchangeRates(batch, needed)) {
                if (rate.requestedDate() == null || rate.currency() == null || !batch.contains(rate.requestedDate())
                        || !needed.contains(rate.currency()) || !rate.appliesTo(rate.requestedDate())) continue;
                var key = new Key(rate.currency(), rate.requestedDate());
                if (rates.putIfAbsent(key, rate) != null) duplicates.add(key);
            }
        }
        duplicates.forEach(rates::remove);
        return new Book(Map.copyOf(rates), null);
    }

    record Key(Currency currency, LocalDate day) {}

    public static final class Book {
        private final Map<Key, FxRate> rates;
        private final InMemoryExchangeRateProvider testRates;

        private Book(Map<Key, FxRate> rates, InMemoryExchangeRateProvider testRates) {
            this.rates = rates;
            this.testRates = testRates;
        }

        /** Перевод на требуемую дату. Обе стороны кросса относятся к одному запрошенному дню. */
        public BigDecimal convert(BigDecimal amount, Currency from, Currency to, LocalDate date) {
            if (amount.signum() == 0 || from == to) return amount;
            if (testRates != null) return amount.multiply(testRates.rateToRub(from))
                    .divide(testRates.rateToRub(to), MathContext.DECIMAL128);
            FxRate source = rates.get(new Key(from, date));
            FxRate target = rates.get(new Key(to, date));
            if ((from != Currency.RUB && source == null) || (to != Currency.RUB && target == null)) return null;
            BigDecimal numerator = amount;
            BigDecimal denominator = BigDecimal.ONE;
            if (source != null) {
                numerator = numerator.multiply(source.rubles());
                denominator = source.nominal();
            }
            if (target != null) {
                numerator = numerator.multiply(target.nominal());
                denominator = denominator.multiply(target.rubles());
            }
            return numerator.divide(denominator, MathContext.DECIMAL128);
        }

        public FxLegs provenance(Currency from, Currency to, LocalDate date) {
            return new FxLegs(rates.get(new Key(from, date)), rates.get(new Key(to, date)));
        }
    }

    public record FxLegs(FxRate from, FxRate to) {}
}
