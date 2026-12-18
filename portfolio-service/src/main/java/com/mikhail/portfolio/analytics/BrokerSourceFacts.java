package com.mikhail.portfolio.analytics;

import com.mikhail.portfolio.events.BrokerImportInbox;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Разбор сохранённых наблюдений выбранного источника и воспроизведение остатков по датам.
 * Источник — только чтение: проводки журнала здесь не создаются и не изменяются.
 */
final class BrokerSourceFacts {
    static final String EXECUTED = "OPERATION_STATE_EXECUTED";
    static final String DEPOSIT = "OPERATION_TYPE_INPUT";
    static final String WITHDRAWAL = "OPERATION_TYPE_OUTPUT";
    static final String DIVIDEND = "OPERATION_TYPE_DIVIDEND";
    static final String COUPON = "OPERATION_TYPE_COUPON";
    static final String BUY = "OPERATION_TYPE_BUY";
    static final String SELL = "OPERATION_TYPE_SELL";
    static final Set<String> TAXES = Set.of("OPERATION_TYPE_DIVIDEND_TAX", "OPERATION_TYPE_TAX");
    static final Set<String> FEES = Set.of("OPERATION_TYPE_BROKER_FEE", "OPERATION_TYPE_SERVICE_FEE",
            "OPERATION_TYPE_ACCOUNT_FEE");

    private BrokerSourceFacts() {}

    record Op(Instant at, LocalDate day, LocalTime time, String type, BigDecimal payment, String paymentCurrency,
              BigDecimal quantity, BigDecimal price, String priceCurrency,
              BigDecimal commission, String commissionCurrency,
              String key, String ticker, String figi, String name, String instrumentType) {}

    interface RubConverter {
        BigDecimal toRub(BigDecimal amount, String currency, LocalDate day);
    }

    record DayState(LocalDate day, Map<String, BigDecimal> positions, BigDecimal cashRub, String reason) {}

    /** Только исполненные и датированные факты; отменённые и ожидающие не проводятся. */
    static List<Op> executed(List<BrokerImportInbox.SourceFact> facts, Set<String> reasons, ZoneId zone) {
        var ops = new ArrayList<Op>();
        for (var fact : facts) {
            if (!EXECUTED.equals(fact.state())) continue;
            var at = instant(fact.time());
            if (at == null) {
                reasons.add("undated_operation");
                continue;
            }
            var zoned = at.atZone(zone);
            ops.add(new Op(at, zoned.toLocalDate(), zoned.toLocalTime(), fact.type(),
                    decimal(fact.payment()), currency(fact.payment()),
                    quantity(fact), decimal(fact.price()), currency(fact.price()),
                    decimal(fact.commission()), currency(fact.commission()),
                    fact.figi() != null ? fact.figi() : fact.ticker(),
                    fact.ticker(), fact.figi(), fact.instrumentName(), fact.instrumentType()));
        }
        ops.sort(Comparator.comparing(Op::at));
        return List.copyOf(ops);
    }

    /** Состояние на конец каждой календарной даты: позиции по выпускам и рублёвый остаток денег. */
    static List<DayState> replay(List<Op> ops, LocalDate from, LocalDate through, RubConverter fx) {
        var byDay = new HashMap<LocalDate, List<Op>>();
        for (var op : ops) {
            if (!op.day().isBefore(from) && !op.day().isAfter(through)) {
                byDay.computeIfAbsent(op.day(), key -> new ArrayList<>()).add(op);
            }
        }
        var positions = new HashMap<String, BigDecimal>();
        BigDecimal cash = BigDecimal.ZERO;
        String reason = null;
        var states = new ArrayList<DayState>();
        for (var day : from.datesUntil(through.plusDays(1)).toList()) {
            for (var op : byDay.getOrDefault(day, List.of())) {
                boolean external = DEPOSIT.equals(op.type()) || WITHDRAWAL.equals(op.type());
                if (external && op.payment() == null) {
                    cash = null;
                    reason = reason == null ? "missing_fx" : reason;
                    continue;
                }
                if (op.payment() != null && cash != null) {
                    var rub = fx.toRub(op.payment(), op.paymentCurrency(), day);
                    if (rub == null) {
                        cash = null;
                        reason = reason == null ? "missing_fx" : reason;
                    } else if (external && ((DEPOSIT.equals(op.type()) && rub.signum() < 0)
                            || (WITHDRAWAL.equals(op.type()) && rub.signum() > 0))) {
                        cash = null;
                        reason = reason == null ? "flow_sign_mismatch" : reason;
                    } else {
                        cash = cash.add(rub);
                    }
                }
                if (op.key() != null && op.quantity() != null
                        && (BUY.equals(op.type()) || SELL.equals(op.type()))) {
                    var delta = BUY.equals(op.type()) ? op.quantity() : op.quantity().negate();
                    var next = positions.merge(op.key(), delta, BigDecimal::add);
                    if (next != null && next.signum() < 0 && reason == null) reason = "position_conflict";
                }
            }
            states.add(new DayState(day, Map.copyOf(positions), cash, reason));
        }
        return List.copyOf(states);
    }

    private static BigDecimal quantity(BrokerImportInbox.SourceFact fact) {
        var executed = decimalText(fact.quantityExecuted());
        return executed != null ? executed : decimalText(fact.quantity());
    }

    private static BigDecimal decimalText(String value) {
        if (value == null) return null;
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static BigDecimal decimal(BrokerImportInbox.SourceMoney money) {
        if (money == null || money.amount() == null) return null;
        try {
            return new BigDecimal(money.amount());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static String currency(BrokerImportInbox.SourceMoney money) {
        return money == null ? null : money.currency();
    }

    private static Instant instant(String value) {
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }
}
