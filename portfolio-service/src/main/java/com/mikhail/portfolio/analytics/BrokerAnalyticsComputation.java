package com.mikhail.portfolio.analytics;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.McftrHistory;
import com.mikhail.portfolio.marketdata.MarketDataClient;

import com.mikhail.portfolio.analytics.BrokerAnalyticsModel.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;


/** Расчёт показателей по фактам выбранного источника: периоды, потоки, выплаты, расходы, результат, XIRR и MCFTR. */
final class BrokerAnalyticsComputation {
    static final ZoneId MOSCOW = MarketCalendar.MOSCOW;
    static final String BENCHMARK_SOURCE = "MOEX ISS · gross TR";
    static final String BENCHMARK_METHOD = "Matched cash flows · ACT/365F";
    static final String RESULT_METHOD = "Modified Dietz · ACT/365F · Europe/Moscow";
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final MathContext MC = MathContext.DECIMAL128;

    private BrokerAnalyticsComputation() {}

    record Range(String key, LocalDate from, LocalDate to) {}

    /** Внешний поток инвестора: пополнение положительно, вывод отрицателен. */
    record Flow(LocalDate day, LocalTime time, BigDecimal signedRub) {}

    record Aggregates(Flows flows, Payouts payouts, Expenses expenses, List<Flow> external,
                      BigDecimal investedBefore, List<MonthlyPayout> monthly, String externalProblem) {}

    record Series(List<Point> value, List<Point> invested, List<Point> profit) {}

    static Range range(String key, LocalDate today, LocalDate firstDay) {
        var normalized = key == null || key.isBlank() ? "MONTH" : key.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "MONTH" -> new Range("MONTH", today.withDayOfMonth(1), today);
            case "QUARTER" -> new Range("QUARTER",
                    today.withMonth(((today.getMonthValue() - 1) / 3) * 3 + 1).withDayOfMonth(1), today);
            case "YEAR" -> new Range("YEAR", today.withDayOfYear(1), today);
            case "ALL" -> new Range("ALL", firstDay == null ? today : firstDay, today);
            default -> throw new IllegalArgumentException("Неизвестный период: " + key);
        };
    }

    static Aggregates aggregate(List<BrokerSourceFacts.Op> ops, Range range,
                                BrokerSourceFacts.RubConverter fx, Set<String> reasons) {
        var fromStart = range.from().atStartOfDay(MOSCOW).toInstant();
        var toEnd = range.to().plusDays(1).atStartOfDay(MOSCOW).toInstant();
        BigDecimal deposits = ZERO;
        BigDecimal withdrawals = ZERO;
        BigDecimal dividends = ZERO;
        BigDecimal coupons = ZERO;
        BigDecimal taxes = ZERO;
        BigDecimal commissions = ZERO;
        int depositsCount = 0;
        int withdrawalsCount = 0;
        int dividendsCount = 0;
        int couponsCount = 0;
        int taxesCount = 0;
        int commissionsCount = 0;
        BigDecimal investedBefore = ZERO;
        var external = new ArrayList<Flow>();
        var monthly = new TreeMap<YearMonth, BigDecimal[]>();
        String externalProblem = null;
        for (var op : ops) {
            boolean inPeriod = !op.at().isBefore(fromStart) && op.at().isBefore(toEnd);
            boolean before = op.at().isBefore(fromStart);
            String type = op.type();
            if (BrokerSourceFacts.DEPOSIT.equals(type) || BrokerSourceFacts.WITHDRAWAL.equals(type)) {
                var rub = fx.toRub(op.payment(), op.paymentCurrency(), op.day());
                if (rub == null) {
                    reasons.add("missing_fx");
                    externalProblem = externalProblem == null ? "missing_fx" : externalProblem;
                    continue;
                }
                boolean deposit = BrokerSourceFacts.DEPOSIT.equals(type);
                if ((deposit && rub.signum() < 0) || (!deposit && rub.signum() > 0)) {
                    reasons.add("flow_sign_mismatch");
                    externalProblem = externalProblem == null ? "flow_sign_mismatch" : externalProblem;
                    continue;
                }
                var amount = rub.abs();
                var signed = deposit ? amount : amount.negate();
                if (before) investedBefore = investedBefore.add(signed);
                if (inPeriod) {
                    if (deposit) {
                        deposits = deposits.add(amount);
                        depositsCount++;
                    } else {
                        withdrawals = withdrawals.add(amount);
                        withdrawalsCount++;
                    }
                    external.add(new Flow(op.day(), op.time(), signed));
                }
                continue;
            }
            if (!inPeriod) continue;
            var payment = fx.toRub(op.payment(), op.paymentCurrency(), op.day());
            if (BrokerSourceFacts.DIVIDEND.equals(type) || BrokerSourceFacts.COUPON.equals(type)) {
                if (payment == null) {
                    reasons.add("missing_fx");
                    continue;
                }
                var amount = payment.abs();
                boolean dividend = BrokerSourceFacts.DIVIDEND.equals(type);
                if (dividend) {
                    dividends = dividends.add(amount);
                    dividendsCount++;
                } else {
                    coupons = coupons.add(amount);
                    couponsCount++;
                }
                var bucket = monthly.computeIfAbsent(YearMonth.from(op.day()), key -> new BigDecimal[]{ZERO, ZERO});
                bucket[dividend ? 0 : 1] = bucket[dividend ? 0 : 1].add(amount);
                continue;
            }
            if (BrokerSourceFacts.TAXES.contains(type)) {
                if (payment == null) {
                    reasons.add("missing_fx");
                    continue;
                }
                taxes = taxes.add(payment.abs());
                taxesCount++;
                continue;
            }
            if (BrokerSourceFacts.FEES.contains(type)) {
                if (payment == null) {
                    reasons.add("missing_fx");
                    continue;
                }
                commissions = commissions.add(payment.abs());
                commissionsCount++;
            }
            if (op.commission() != null) {
                var fee = fx.toRub(op.commission(), op.commissionCurrency(), op.day());
                if (fee != null && fee.signum() != 0) {
                    commissions = commissions.add(fee.abs());
                    commissionsCount++;
                }
            }
        }
        var net = deposits.subtract(withdrawals);
        return new Aggregates(
                new Flows(text(deposits), depositsCount, text(withdrawals), withdrawalsCount, text(net),
                        text(investedBefore), text(net)),
                new Payouts(text(dividends), dividendsCount, text(coupons), couponsCount),
                new Expenses(text(taxes), taxesCount, text(commissions), commissionsCount),
                List.copyOf(external), investedBefore,
                monthly.entrySet().stream()
                        .map(entry -> new MonthlyPayout(entry.getKey().toString(),
                                text(entry.getValue()[0]), text(entry.getValue()[1])))
                        .toList(), externalProblem);
    }

    /** Оценка перед первым включённым движением: состояние на конец предыдущего дня. */
    static BrokerValuation.Value startValue(Range range, LocalDate firstDay,
                                            Map<LocalDate, BrokerValuation.Value> values, String historyReason) {
        if (historyReason != null) return new BrokerValuation.Value(null, null, historyReason);
        var boundary = range.from().minusDays(1);
        if (boundary.isBefore(firstDay)) return new BrokerValuation.Value(ZERO, ZERO, null);
        var value = values.get(boundary);
        return value == null ? new BrokerValuation.Value(null, null, "unconfirmed_start") : value;
    }

    /** Текущее состояние — снимок брокера; реконструкция используется только если снимок неполный. */
    static BrokerValuation.Value endValue(BrokerPortfolio snapshot, Map<LocalDate, BrokerValuation.Value> values,
                                          LocalDate today) {
        if (snapshot != null && !snapshot.partial() && snapshot.totalRub() != null) {
            var total = decimal(snapshot.totalRub());
            if (total != null) return new BrokerValuation.Value(total, null, null);
        }
        var value = values.get(today);
        return value == null ? new BrokerValuation.Value(null, null, "unconfirmed_end") : value;
    }

    static Result result(Range range, Aggregates aggregates, BrokerValuation.Value start, BrokerValuation.Value end,
                         String historyReason, Map<LocalDate, BrokerValuation.Value> values,
                         LocalDate today, LocalDate firstDay) {
        String reason = null;
        BigDecimal profit = null;
        BigDecimal percent = null;
        if (aggregates.externalProblem() != null) {
            reason = aggregates.externalProblem();
        } else if (start == null || start.total() == null) {
            reason = start == null ? historyReason : start.reason();
        } else if (end == null || end.total() == null) {
            reason = end == null ? "unconfirmed_end" : end.reason();
        } else {
            profit = end.total().subtract(start.total()).subtract(netFlows(aggregates));
            long totalDays = ChronoUnit.DAYS.between(range.from(), range.to()) + 1;
            BigDecimal weighted = ZERO;
            for (var flow : aggregates.external()) {
                long remaining = Math.max(0, ChronoUnit.DAYS.between(flow.day(), range.to()));
                var weight = BigDecimal.valueOf(remaining).divide(BigDecimal.valueOf(totalDays), MC);
                weighted = weighted.add(weight.multiply(flow.signedRub()));
            }
            var base = start.total().add(weighted);
            if (base.signum() > 0) {
                percent = profit.multiply(HUNDRED).divide(base, MC).setScale(2, RoundingMode.HALF_EVEN);
            } else {
                reason = "nonpositive_base";
            }
        }

        String dayBasis = null;
        String dayReason = null;
        BigDecimal dayChange = null;
        BigDecimal dayPercent = null;
        if (aggregates.externalProblem() != null) {
            dayReason = aggregates.externalProblem();
        } else if (end != null && end.total() != null && firstDay != null) {
            LocalDate previous = null;
            BigDecimal previousValue = null;
            for (var day = today.minusDays(1); !day.isBefore(firstDay); day = day.minusDays(1)) {
                var value = values.get(day);
                if (value != null && value.total() != null) {
                    previous = day;
                    previousValue = value.total();
                    break;
                }
            }
            if (previous == null) {
                dayReason = "no_previous_valuation";
            } else {
                BigDecimal between = ZERO;
                for (var flow : aggregates.external()) {
                    if (flow.day().isAfter(previous) && !flow.day().isAfter(today)) between = between.add(flow.signedRub());
                }
                dayChange = end.total().subtract(previousValue).subtract(between);
                if (previousValue.signum() > 0) {
                    dayPercent = dayChange.multiply(HUNDRED).divide(previousValue, MC).setScale(2, RoundingMode.HALF_EVEN);
                }
                dayBasis = previous.toString();
            }
        } else {
            dayReason = reason != null ? reason : "unconfirmed_end";
        }

        return new Result(text(profit), text(percent), RESULT_METHOD,
                start == null ? null : text(start.total()), end == null ? null : text(end.total()),
                text(dayChange), text(dayPercent), dayBasis, reason != null ? reason : dayReason);
    }

    static Series points(Range range, Aggregates aggregates, Map<LocalDate, BrokerValuation.Value> values,
                         BrokerValuation.Value start, BrokerValuation.Value end, LocalDate today, String historyReason) {
        var value = new ArrayList<Point>();
        var invested = new ArrayList<Point>();
        var profit = new ArrayList<Point>();
        var flowsByDay = aggregates.external().stream()
                .collect(Collectors.groupingBy(Flow::day, TreeMap::new, Collectors.toList()));
        BigDecimal cumulative = aggregates.investedBefore();
        BigDecimal periodFlows = ZERO;
        for (var day : range.from().datesUntil(range.to().plusDays(1)).toList()) {
            for (var flow : flowsByDay.getOrDefault(day, List.of())) {
                cumulative = cumulative.add(flow.signedRub());
                periodFlows = periodFlows.add(flow.signedRub());
            }
            invested.add(new Point(day, text(cumulative), null));
            // Текущая точка берётся из снимка только при подтверждённой истории: иначе ряд не выдаёт
            // сегодняшнее состояние за историческую оценку.
            var current = historyReason == null && day.equals(today) && end != null && end.total() != null
                    ? end : values.get(day);
            if (current == null || current.total() == null) {
                String why = historyReason != null ? historyReason
                        : (current == null ? "before_history_start" : current.reason());
                value.add(new Point(day, null, why));
                profit.add(new Point(day, null, why));
                continue;
            }
            value.add(new Point(day, text(current.total()), null));
            if (aggregates.externalProblem() != null) {
                profit.add(new Point(day, null, aggregates.externalProblem()));
            } else if (start == null || start.total() == null) {
                profit.add(new Point(day, null, historyReason != null ? historyReason : start.reason()));
            } else {
                profit.add(new Point(day, text(current.total().subtract(start.total()).subtract(periodFlows)), null));
            }
        }
        return new Series(List.copyOf(value), List.copyOf(invested), List.copyOf(profit));
    }

    static LedgerAnalyticsService.Xirr xirr(Range range, List<Flow> flows, BrokerValuation.Value start,
                                            BrokerValuation.Value end, String historyReason, String flowProblem) {
        String mode = "ALL".equals(range.key()) ? "inception" : "period";
        String reason = null;
        XirrCalculator.Root root = null;
        if (flowProblem != null) {
            reason = flowProblem;
        } else if (start == null || start.total() == null) {
            reason = start == null ? historyReason : start.reason();
        } else if (!range.from().isBefore(range.to())) {
            reason = "invalid_period";
        } else if (end == null || end.total() == null) {
            reason = end == null ? "unconfirmed_end" : end.reason();
        } else {
            var coefficients = new HashMap<LocalDate, BigDecimal>();
            coefficients.merge(range.from(), start.total().negate(), BigDecimal::add);
            for (var flow : flows) coefficients.merge(flow.day(), flow.signedRub().negate(), BigDecimal::add);
            coefficients.merge(range.to(), end.total(), BigDecimal::add);
            root = XirrCalculator.solve(range.from(), coefficients);
            reason = root.reason();
        }
        return new LedgerAnalyticsService.Xirr(reason == null ? "confirmed" : "unavailable", reason, mode,
                range.from(), range.to(), "RUB", "ACT/365F",
                root == null ? null : LedgerFinancials.decimal(root.rate()),
                root == null ? null : LedgerFinancials.decimal(root.residual()));
    }

    static LedgerAnalyticsService.Benchmark benchmark(MarketDataClient market, Range range, List<Flow> flows,
                                                      BrokerValuation.Value start, BrokerValuation.Value end,
                                                      LedgerAnalyticsService.Xirr xirr, String historyReason,
                                                      String flowProblem) {
        if (flowProblem != null) return unavailableBenchmark(flowProblem, range, xirr);
        if (start == null || start.total() == null) {
            return unavailableBenchmark(start == null ? historyReason : start.reason(), range, xirr);
        }
        if (end == null || end.total() == null) {
            return unavailableBenchmark(end == null ? "unconfirmed_end" : end.reason(), range, xirr);
        }
        if (!range.from().isBefore(range.to())) return unavailableBenchmark("invalid_period", range, xirr);
        try {
            var history = market.mcftrHistory(range.from(), range.to());
            var external = flows.stream()
                    .map(flow -> new McftrBenchmarkModel.ExternalFlow(flow.day(), flow.time(), flow.signedRub()))
                    .toList();
            var simulated = McftrBenchmarkModel.evaluate(range.from(), range.to(), start.total(), history, external, xirr);
            boolean available = "available".equals(simulated.status());
            return new LedgerAnalyticsService.Benchmark(simulated.status(), simulated.reason(), McftrHistory.SERIES,
                    BENCHMARK_SOURCE, McftrHistory.CURRENCY, BENCHMARK_METHOD, range.from(), range.to(),
                    simulated.suggestedFrom(), simulated.suggestedThrough(),
                    available ? LedgerFinancials.decimal(simulated.annualRate()) : null,
                    available ? LedgerFinancials.decimal(simulated.residual()) : null,
                    available ? LedgerFinancials.decimal(simulated.deltaPercentagePoints()) : null,
                    available ? simulated.points().stream()
                            .map(point -> new LedgerAnalyticsService.BenchmarkPoint(point.date(),
                                    LedgerFinancials.decimal(point.value())))
                            .toList() : null,
                    xirr);
        } catch (RuntimeException unavailable) {
            return unavailableBenchmark("mcftr_coverage_unproven", range, xirr);
        }
    }

    static LedgerAnalyticsService.Benchmark unavailableBenchmark(String reason, Range range,
                                                                 LedgerAnalyticsService.Xirr xirr) {
        return new LedgerAnalyticsService.Benchmark("unavailable", reason, McftrHistory.SERIES, BENCHMARK_SOURCE,
                McftrHistory.CURRENCY, BENCHMARK_METHOD, range.from(), range.to(), null, null, null, null, null, null,
                xirr);
    }

    private static BigDecimal netFlows(Aggregates aggregates) {
        BigDecimal net = ZERO;
        for (var flow : aggregates.external()) net = net.add(flow.signedRub());
        return net;
    }

    static String text(BigDecimal value) {
        return LedgerFinancials.decimal(value);
    }

    static BigDecimal decimal(String value) {
        if (value == null) return null;
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}