package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Transaction;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.model.Position;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Остаточная средневзвешенная база legacy-сделок, не переписывает факты журнала. */
final class LegacyPositionBasis {
    private static final MathContext PRECISION = MathContext.DECIMAL128;

    static LocalDate day(Transaction transaction) {
        return transaction.executedAt().atZoneSameInstant(MarketCalendar.MOSCOW).toLocalDate();
    }

    static List<Transaction> sorted(List<Transaction> transactions, LocalDate through) {
        Instant now = Instant.now();
        return transactions.stream().filter(tx -> !day(tx).isAfter(through) && !tx.executedAt().toInstant().isAfter(now))
                .sorted(Comparator.comparing((Transaction tx) -> tx.executedAt().toInstant())
                        .thenComparing(Transaction::id)).toList();
    }

    static Map<String, State> replay(List<Transaction> transactions, Currency base, ExchangeRateProvider.Book rates) {
        var state = new HashMap<String, State>();
        for (Transaction transaction : transactions) apply(state, transaction, base, rates);
        return state;
    }

    static void apply(Map<String, State> states, Transaction tx, Currency base, ExchangeRateProvider.Book rates) {
        if (tx.type() == com.mikhail.common.domain.TransactionType.DIVIDEND) return;
        State position = states.computeIfAbsent(tx.ticker(), key -> new State(tx.currency()));
        if (position.currency != tx.currency()) {
            position.inconsistent = true;
            return;
        }
        switch (tx.type()) {
            case BUY -> {
                var cost = tx.netAmount();
                position.quantity = position.quantity.add(tx.quantity());
                position.nativeCost = position.nativeCost.add(cost);
                var baseCost = rates == null ? null : rates.convert(cost, tx.currency(), base, day(tx));
                position.baseCost = position.baseCost == null || baseCost == null ? null : position.baseCost.add(baseCost);
            }
            case SELL -> {
                BigDecimal left = position.quantity.subtract(tx.quantity());
                if (left.signum() < 0) {
                    position.inconsistent = true;
                    return;
                }
                if (left.signum() == 0) {
                    if (!position.inconsistent) states.remove(tx.ticker());
                } else {
                    position.nativeCost = position.nativeCost.multiply(left).divide(position.quantity, PRECISION);
                    if (position.baseCost != null) {
                        position.baseCost = position.baseCost.multiply(left).divide(position.quantity, PRECISION);
                    }
                    position.quantity = left;
                }
            }
            case DIVIDEND -> { }
        }
    }

    static Set<String> unreconciled(List<Position> current, Map<String, State> replayed) {
        var unknown = new HashSet<String>();
        var present = new HashSet<String>();
        for (var position : current) {
            present.add(position.getTicker());
            var state = replayed.get(position.getTicker());
            if (state == null || !state.matchesQuantity(position)) unknown.add(position.getTicker());
        }
        for (var entry : replayed.entrySet()) {
            if (entry.getValue().inconsistent || !present.contains(entry.getKey())) unknown.add(entry.getKey());
        }
        return unknown;
    }

    static final class State {
        final Currency currency;
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal nativeCost = BigDecimal.ZERO;
        BigDecimal baseCost = BigDecimal.ZERO;
        boolean inconsistent;

        State(Currency currency) { this.currency = currency; }

        boolean matchesQuantity(Position position) {
            return !inconsistent && currency.getCode().equals(position.getCurrency())
                    && quantity.compareTo(position.getQuantity()) == 0;
        }

        boolean matchesBasis(Position position) {
            return matchesQuantity(position) && quantity.signum() > 0
                    && nativeCost.divide(quantity, 8, RoundingMode.HALF_UP)
                            .compareTo(position.getAveragePrice()) == 0;
        }
    }
}
