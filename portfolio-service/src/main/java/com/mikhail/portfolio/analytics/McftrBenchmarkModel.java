package com.mikhail.portfolio.analytics;

import com.mikhail.common.marketdata.McftrHistory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Simulates a notional RUB account tracking MOEX MCFTR gross total return closes
 * using the same external deposit/withdrawal flows and ACT/365F XIRR convention
 * as portfolio analytics (E0.5b model with 19:00 MSK MCFTR session cutoff).
 */
final class McftrBenchmarkModel {
    static final LocalTime SCHEDULE_CUTOFF = LocalTime.of(19, 0);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final MathContext MC = MathContext.DECIMAL128;
    private static final Set<String> PORTFOLIO_PRECONDITIONS = Set.of(
            "incomplete_history", "unknown_start", "unconfirmed_start", "unconfirmed_end", "missing_flow_fx");
    private static final Set<MonthDay> MOEX_HOLIDAYS = Set.of(
            MonthDay.of(12, 31), MonthDay.of(1, 1), MonthDay.of(1, 2), MonthDay.of(1, 7),
            MonthDay.of(2, 23), MonthDay.of(3, 8), MonthDay.of(5, 1),
            MonthDay.of(5, 9), MonthDay.of(6, 12), MonthDay.of(11, 4));
    static final SessionCalendar MOEX_MCFTR_CALENDAR = new SessionCalendar() {
        @Override
        public boolean isExpectedSession(LocalDate day) {
            DayOfWeek dow = day.getDayOfWeek();
            return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !MOEX_HOLIDAYS.contains(MonthDay.from(day));
        }

        @Override
        public LocalTime cutoffFor(LocalDate day) {
            return SCHEDULE_CUTOFF;
        }
    };

    private McftrBenchmarkModel() {}

    record ExternalFlow(LocalDate day, LocalTime time, BigDecimal signedRubAmount) {}

    record Point(LocalDate date, BigDecimal value) {}

    record Result(
            String status,
            String reason,
            LocalDate suggestedFrom,
            LocalDate suggestedThrough,
            BigDecimal annualRate,
            BigDecimal residual,
            BigDecimal deltaPercentagePoints,
            List<Point> points
    ) {
        static Result unavailable(String reason) {
            return new Result("unavailable", reason, null, null, null, null, null, List.of());
        }

        static Result unavailable(String reason, LocalDate suggestedFrom, LocalDate suggestedThrough) {
            return new Result("unavailable", reason, suggestedFrom, suggestedThrough, null, null, null, List.of());
        }
    }

    interface SessionCalendar {
        boolean isExpectedSession(LocalDate day);

        LocalTime cutoffFor(LocalDate day);

        static SessionCalendar synthetic(Map<LocalDate, LocalTime> cutoffsBySessionDay) {
            var copy = Map.copyOf(cutoffsBySessionDay);
            return new SessionCalendar() {
                @Override
                public boolean isExpectedSession(LocalDate day) {
                    return copy.containsKey(day);
                }

                @Override
                public LocalTime cutoffFor(LocalDate day) {
                    return copy.get(day);
                }
            };
        }
    }

    static Result evaluate(LocalDate from, LocalDate through, BigDecimal startValueRub, McftrHistory history,
                           List<ExternalFlow> flows, LedgerAnalyticsService.Xirr portfolioXirr) {
        return evaluate(from, through, startValueRub, history, flows, portfolioXirr, MOEX_MCFTR_CALENDAR);
    }

    static Result evaluate(LocalDate from, LocalDate through, BigDecimal startValueRub, McftrHistory history,
                           List<ExternalFlow> flows, LedgerAnalyticsService.Xirr portfolioXirr,
                           SessionCalendar calendar) {
        if (from == null || through == null || !from.isBefore(through)) {
            return Result.unavailable("invalid_period");
        }
        if (portfolioXirr != null && portfolioXirr.reason() != null
                && PORTFOLIO_PRECONDITIONS.contains(portfolioXirr.reason())) {
            return Result.unavailable(portfolioXirr.reason());
        }
        if (history == null || !history.available()) {
            return Result.unavailable(history != null && history.reason() != null
                    ? history.reason() : "mcftr_coverage_unproven");
        }
        if (!McftrHistory.SERIES.equals(history.series())
                || !McftrHistory.BOARD.equals(history.board())
                || !McftrHistory.CURRENCY.equals(history.currency())) {
            return Result.unavailable("benchmark_identity_mismatch");
        }
        if (history.coveredFrom() == null || history.coveredThrough() == null
                || history.coveredFrom().isAfter(from) || history.coveredThrough().isBefore(through)) {
            return Result.unavailable("mcftr_coverage_unproven");
        }

        TreeMap<LocalDate, BigDecimal> closes = parseCloses(history);
        if (closes == null) {
            return Result.unavailable("mcftr_coverage_unproven");
        }
        if (!closes.containsKey(from) || !closes.containsKey(through)) {
            LocalDate suggestedFrom = closes.ceilingKey(from);
            LocalDate suggestedThrough = closes.floorKey(through);
            if (suggestedFrom == null || suggestedThrough == null || !suggestedFrom.isBefore(suggestedThrough)
                    || hasMissingExpectedClose(suggestedFrom, suggestedThrough, closes, calendar)) {
                suggestedFrom = null;
                suggestedThrough = null;
            }
            return Result.unavailable("boundary_not_trading", suggestedFrom, suggestedThrough);
        }
        if (hasMissingExpectedClose(from, through, closes, calendar)) {
            return Result.unavailable("missing_expected_close");
        }
        if (startValueRub == null) {
            return Result.unavailable("unconfirmed_start");
        }
        if (startValueRub.signum() <= 0) {
            return Result.unavailable("nonpositive_benchmark_opening");
        }

        Map<LocalDate, List<ExternalFlow>> flowsByDay = groupFlows(from, through, flows);
        BigDecimal close = closes.get(from);
        Fraction units = Fraction.of(startValueRub).divide(close);
        Fraction pending = Fraction.ZERO;
        var points = new ArrayList<Point>();
        points.add(new Point(from, startValueRub));
        var coefficients = new HashMap<LocalDate, BigDecimal>();
        coefficients.put(from, startValueRub.negate());

        LocalDate day = from.plusDays(1);
        while (!day.isAfter(through)) {
            BigDecimal dayClose = closes.get(day);
            List<ExternalFlow> dayFlows = flowsByDay.getOrDefault(day, List.of());
            if (dayClose != null) {
                LocalTime cutoff = calendar.cutoffFor(day);
                if (cutoff == null) {
                    return Result.unavailable("unknown_benchmark_calendar");
                }
                for (var flow : dayFlows) {
                    if (flow.time() != null && flow.time().isBefore(cutoff)) {
                        pending = pending.add(Fraction.of(flow.signedRubAmount()));
                        coefficients.merge(day, flow.signedRubAmount().negate(), BigDecimal::add);
                    }
                }
                close = dayClose;
                if (pending.signum() != 0) {
                    units = units.add(pending.divide(close));
                    if (units.signum() < 0) {
                        return Result.unavailable("benchmark_funding");
                    }
                    pending = Fraction.ZERO;
                }
                for (var flow : dayFlows) {
                    if (flow.time() == null || !flow.time().isBefore(cutoff)) {
                        pending = pending.add(Fraction.of(flow.signedRubAmount()));
                        coefficients.merge(day, flow.signedRubAmount().negate(), BigDecimal::add);
                    }
                }
            } else {
                for (var flow : dayFlows) {
                    pending = pending.add(Fraction.of(flow.signedRubAmount()));
                    coefficients.merge(day, flow.signedRubAmount().negate(), BigDecimal::add);
                }
            }
            Fraction dayValue = pending.add(units.multiply(close));
            if (dayValue.signum() < 0) {
                return Result.unavailable("benchmark_funding");
            }
            points.add(new Point(day, dayValue.toBigDecimal()));
            day = day.plusDays(1);
        }

        BigDecimal terminal = points.getLast().value();
        coefficients.merge(through, terminal, BigDecimal::add);
        XirrCalculator.Root benchmarkRoot = XirrCalculator.solve(from, coefficients);
        if (benchmarkRoot.reason() != null) {
            return Result.unavailable("benchmark:" + benchmarkRoot.reason());
        }
        if (portfolioXirr == null || !"confirmed".equals(portfolioXirr.status()) || portfolioXirr.annualRate() == null) {
            String portReason = portfolioXirr == null || portfolioXirr.reason() == null
                    ? "unavailable" : portfolioXirr.reason();
            return Result.unavailable("portfolio:" + portReason);
        }
        BigDecimal deltaPp = new BigDecimal(portfolioXirr.annualRate())
                .subtract(benchmarkRoot.rate(), MC)
                .multiply(HUNDRED, MC);
        return new Result("available", null, null, null,
                benchmarkRoot.rate(), benchmarkRoot.residual(), deltaPp, List.copyOf(points));
    }

    private static TreeMap<LocalDate, BigDecimal> parseCloses(McftrHistory history) {
        if (history.points() == null) {
            return null;
        }
        var closes = new TreeMap<LocalDate, BigDecimal>();
        for (var point : history.points()) {
            if (point == null || point.date() == null || point.close() == null || point.close().isBlank()) {
                return null;
            }
            if (point.date().isBefore(history.coveredFrom()) || point.date().isAfter(history.coveredThrough())) {
                return null;
            }
            try {
                BigDecimal value = new BigDecimal(point.close());
                if (value.signum() <= 0 || closes.putIfAbsent(point.date(), value) != null) {
                    return null;
                }
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        return closes;
    }

    private static boolean hasMissingExpectedClose(LocalDate from, LocalDate through,
                                                   TreeMap<LocalDate, BigDecimal> closes,
                                                   SessionCalendar calendar) {
        LocalDate day = from.plusDays(1);
        while (day.isBefore(through)) {
            if (!closes.containsKey(day) && calendar.isExpectedSession(day)) {
                return true;
            }
            day = day.plusDays(1);
        }
        return false;
    }

    private static Map<LocalDate, List<ExternalFlow>> groupFlows(LocalDate from, LocalDate through,
                                                                 List<ExternalFlow> flows) {
        var grouped = new HashMap<LocalDate, List<ExternalFlow>>();
        if (flows == null) {
            return grouped;
        }
        for (var flow : flows) {
            if (flow == null || flow.day() == null || flow.signedRubAmount() == null
                    || flow.signedRubAmount().signum() == 0
                    || !flow.day().isAfter(from) || flow.day().isAfter(through)) {
                continue;
            }
            grouped.computeIfAbsent(flow.day(), ignored -> new ArrayList<>()).add(flow);
        }
        var order = Comparator.comparing(
                (ExternalFlow f) -> f.time() == null ? LocalTime.MAX : f.time());
        grouped.values().forEach(list -> list.sort(order));
        return grouped;
    }

    private static final class Fraction {
        static final Fraction ZERO = new Fraction(BigInteger.ZERO, BigInteger.ONE);
        private final BigInteger num;
        private final BigInteger den;

        private Fraction(BigInteger num, BigInteger den) {
            if (num.signum() == 0) {
                this.num = BigInteger.ZERO;
                this.den = BigInteger.ONE;
            } else {
                BigInteger signDen = den;
                BigInteger signNum = num;
                if (signDen.signum() < 0) {
                    signNum = signNum.negate();
                    signDen = signDen.negate();
                }
                BigInteger gcd = signNum.abs().gcd(signDen);
                this.num = signNum.divide(gcd);
                this.den = signDen.divide(gcd);
            }
        }

        static Fraction of(BigDecimal value) {
            if (value.signum() == 0) {
                return ZERO;
            }
            int scale = value.scale();
            if (scale >= 0) {
                return new Fraction(value.unscaledValue(), BigInteger.TEN.pow(scale));
            }
            return new Fraction(value.unscaledValue().multiply(BigInteger.TEN.pow(-scale)), BigInteger.ONE);
        }

        Fraction add(Fraction other) {
            if (other.num.signum() == 0) {
                return this;
            }
            if (this.num.signum() == 0) {
                return other;
            }
            return new Fraction(
                    this.num.multiply(other.den).add(other.num.multiply(this.den)),
                    this.den.multiply(other.den));
        }

        Fraction multiply(BigDecimal value) {
            if (this.num.signum() == 0 || value.signum() == 0) {
                return ZERO;
            }
            Fraction other = Fraction.of(value);
            return new Fraction(this.num.multiply(other.num), this.den.multiply(other.den));
        }

        Fraction divide(BigDecimal value) {
            if (this.num.signum() == 0) {
                return ZERO;
            }
            Fraction other = Fraction.of(value);
            return new Fraction(this.num.multiply(other.den), this.den.multiply(other.num));
        }

        int signum() {
            return num.signum();
        }

        BigDecimal toBigDecimal() {
            if (num.signum() == 0) {
                return BigDecimal.ZERO;
            }
            try {
                return new BigDecimal(num).divide(new BigDecimal(den));
            } catch (ArithmeticException nonTerminating) {
                return new BigDecimal(num).divide(new BigDecimal(den), MC);
            }
        }
    }
}