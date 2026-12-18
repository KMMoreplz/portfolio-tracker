package com.mikhail.portfolio.analytics;

import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Историческая оценка позиций брокерского источника по подтверждённым дневным свечам конкретного выпуска.
 * Одна серия читается одним запросом на диапазон; сбой одной серии не обнуляет остальные.
 */
final class BrokerValuation {

    record Series(java.util.NavigableMap<LocalDate, MarketDataCandle> candles, String reason) {
        static Series unavailable(String reason) {
            return new Series(new TreeMap<>(), reason);
        }
    }

    record Value(BigDecimal total, BigDecimal securities, String reason) {}

    private final MarketDataClient market;

    BrokerValuation(MarketDataClient market) {
        this.market = market;
    }

    Map<String, Series> loadSeries(Collection<BrokerSourceFacts.Op> instruments, LocalDate from, LocalDate to) {
        var result = new LinkedHashMap<String, Series>();
        for (var op : instruments) {
            result.put(op.key(), load(op, from, to));
        }
        return result;
    }

    private Series load(BrokerSourceFacts.Op op, LocalDate from, LocalDate to) {
        if (op.ticker() == null || op.ticker().isBlank()) {
            return Series.unavailable("instrument_metadata_unavailable");
        }
        try {
            var info = market.instrumentInfo(op.ticker(), null).orElse(null);
            if (info == null || info.isin() == null || info.currency() == null) {
                return Series.unavailable("instrument_metadata_unavailable");
            }
            var identity = info.identity();
            if (op.figi() != null && identity != null && identity.figi() != null && !op.figi().equals(identity.figi())) {
                return Series.unavailable("instrument_identity_mismatch");
            }
            var candles = market.issueHistory(op.ticker(), info.isin(), from, to).orElse(null);
            if (candles == null) return Series.unavailable("missing_close");
            var byDate = new TreeMap<LocalDate, MarketDataCandle>();
            for (var candle : candles) {
                if (LedgerValuation.isValidCandle(info.isin(), info.currency(), candle, from, to)) {
                    byDate.put(candle.date(), candle);
                }
            }
            return byDate.isEmpty() ? Series.unavailable("missing_close") : new Series(byDate, null);
        } catch (RuntimeException unavailable) {
            // Недоступность одной серии не отменяет остальные: причина остаётся у зависимого показателя.
            return Series.unavailable("market_data_unavailable");
        }
    }

    Value value(BrokerSourceFacts.DayState state, Map<String, Series> series, BrokerSourceFacts.RubConverter fx) {
        String reason = state.reason();
        if (state.cashRub() == null && reason == null) reason = "missing_fx";
        BigDecimal securities = BigDecimal.ZERO;
        for (var entry : state.positions().entrySet()) {
            if (entry.getValue().signum() == 0) continue;
            var instrument = series.get(entry.getKey());
            if (instrument == null || instrument.reason() != null) {
                reason = reason == null ? (instrument == null ? "instrument_unresolved" : instrument.reason()) : reason;
                continue;
            }
            var candle = closeOn(instrument, state.day());
            var price = candle == null ? null : unitPrice(candle);
            if (price == null) {
                reason = reason == null ? "missing_close" : reason;
                continue;
            }
            var rub = fx.toRub(price.multiply(entry.getValue()), candle.currency(), state.day());
            if (rub == null) {
                reason = reason == null ? "missing_fx" : reason;
                continue;
            }
            securities = securities.add(rub);
        }
        if (reason != null) return new Value(null, null, reason);
        return new Value(securities.add(state.cashRub()), securities, null);
    }

    /**
     * Закрытие именно этой сессии. На неторговый день допустима последняя подтверждённая свеча,
     * а на ожидаемый торговый день её отсутствие — пропуск, а не перенос предыдущей цены.
     */
    private static MarketDataCandle closeOn(Series instrument, LocalDate day) {
        var exact = instrument.candles().get(day);
        if (exact != null) return exact;
        if (McftrBenchmarkModel.MOEX_MCFTR_CALENDAR.isExpectedSession(day)) return null;
        var previous = instrument.candles().floorEntry(day);
        return previous == null ? null : previous.getValue();
    }

    /**
     * Цена единицы в валюте свечи. Для облигации это номинал × чистый процент + НКД на дату свечи,
     * а не рублёвая цена текущего снимка и не CLOSE в процентах.
     */
    static BigDecimal unitPrice(MarketDataCandle candle) {
        if (candle.instrument() != null && candle.instrument().isBond()) {
            var bond = candle.bondPrice();
            return bond == null || !bond.isValid() ? null : bond.dirtyPrice();
        }
        return candle.close();
    }
}
