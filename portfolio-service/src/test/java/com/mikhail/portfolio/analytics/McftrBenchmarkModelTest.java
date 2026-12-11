package com.mikhail.portfolio.analytics;

import com.mikhail.common.marketdata.McftrHistory;
import com.mikhail.common.marketdata.McftrHistory.Point;
import com.mikhail.portfolio.analytics.LedgerAnalyticsService.Xirr;
import com.mikhail.portfolio.analytics.McftrBenchmarkModel.ExternalFlow;
import com.mikhail.portfolio.analytics.McftrBenchmarkModel.SessionCalendar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class McftrBenchmarkModelTest {
    private static final BigDecimal RATE_TOL = new BigDecimal("1e-12");
    private static final BigDecimal PP_TOL = new BigDecimal("2e-10");

    @Test
    void reproducesE05bFlatAndPositiveCases() {
        var start = LocalDate.of(2030, 1, 4);
        var d07 = LocalDate.of(2030, 1, 7);
        var d14 = LocalDate.of(2030, 1, 14);
        var end = LocalDate.of(2031, 1, 4);
        var calendar = synthetic(start, d07, d14, end);

        var flatHistory = McftrHistory.available(start, end, List.of(
                new Point(start, "10"), new Point(d07, "10"), new Point(d14, "10"), new Point(end, "10")));
        var flatFlows = List.of(
                new ExternalFlow(d07, LocalTime.of(11, 20), new BigDecimal("40")),
                new ExternalFlow(LocalDate.of(2030, 1, 12), LocalTime.of(12, 0), new BigDecimal("-20")));
        var flat = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), flatHistory, flatFlows,
                confirmedXirr(start, end, "0"), calendar);

        assertEquals("available", flat.status());
        assertNull(flat.reason());
        assertClose(new BigDecimal("0"), flat.annualRate(), RATE_TOL);
        assertClose(new BigDecimal("0"), flat.deltaPercentagePoints(), PP_TOL);
        assertEquals(0, flat.points().getLast().value().compareTo(new BigDecimal("120")));
        assertEquals(0, flat.points().stream()
                .filter(p -> p.date().equals(LocalDate.of(2030, 1, 12)))
                .findFirst().orElseThrow().value().compareTo(new BigDecimal("120")));

        var positiveHistory = McftrHistory.available(start, end, List.of(
                new Point(start, "10"), new Point(d07, "10"), new Point(d14, "10"), new Point(end, "11")));
        var positive = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), positiveHistory, List.of(),
                confirmedXirr(start, end, "0.2"), calendar);

        assertEquals("available", positive.status());
        assertClose(new BigDecimal("0.1"), positive.annualRate(), RATE_TOL);
        assertClose(new BigDecimal("10"), positive.deltaPercentagePoints(), PP_TOL);
        assertEquals(0, positive.points().getLast().value().compareTo(new BigDecimal("110")));
    }

    @Test
    void reproducesE05bCutoffAndDateOnlyTiming() {
        var start = LocalDate.of(2030, 1, 4);
        var d07 = LocalDate.of(2030, 1, 7);
        var d14 = LocalDate.of(2030, 1, 14);
        var end = LocalDate.of(2031, 1, 4);
        var calendar = synthetic(start, d07, d14, end);
        var history = McftrHistory.available(start, end, List.of(
                new Point(start, "10"), new Point(d07, "10"), new Point(d14, "20"), new Point(end, "20")));

        var atClose = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), history,
                List.of(new ExternalFlow(d07, LocalTime.of(18, 50), new BigDecimal("40"))),
                confirmedXirr(start, end, "0"), calendar);
        var dateOnly = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), history,
                List.of(new ExternalFlow(d07, null, new BigDecimal("40"))),
                confirmedXirr(start, end, "0"), calendar);

        for (var result : List.of(atClose, dateOnly)) {
            assertEquals("available", result.status());
            assertClose(new BigDecimal("0.71645859147848526413"), result.annualRate(), RATE_TOL);
            assertClose(new BigDecimal("-71.645859147848526413"), result.deltaPercentagePoints(), PP_TOL);
            assertEquals(0, result.points().getLast().value().compareTo(new BigDecimal("240")));
        }

        // Real default MOEX MCFTR cutoff is 19:00 MSK: 18:59 buys at same close, 19:00 waits for next close.
        var rStart = LocalDate.of(2025, 12, 8);
        var rMid = LocalDate.of(2025, 12, 9);
        var rEnd = LocalDate.of(2025, 12, 10);
        var moexHistory = McftrHistory.available(rStart, rEnd, List.of(
                new Point(rStart, "10"), new Point(rMid, "10"), new Point(rEnd, "10.1")));
        var beforeCutoff = McftrBenchmarkModel.evaluate(rStart, rEnd, new BigDecimal("100"), moexHistory,
                List.of(new ExternalFlow(rMid, LocalTime.of(18, 59, 59), new BigDecimal("40"))),
                confirmedXirr(rStart, rEnd, "0"));
        var onCutoff = McftrBenchmarkModel.evaluate(rStart, rEnd, new BigDecimal("100"), moexHistory,
                List.of(new ExternalFlow(rMid, LocalTime.of(19, 0), new BigDecimal("40"))),
                confirmedXirr(rStart, rEnd, "0"));

        assertEquals("available", beforeCutoff.status());
        assertEquals("available", onCutoff.status());
        assertEquals(0, beforeCutoff.points().getLast().value().compareTo(new BigDecimal("141.4")));
        assertEquals(0, onCutoff.points().getLast().value().compareTo(new BigDecimal("141")));
    }

    @Test
    void reproducesE05bDividendTrFinalOutflowAndWeekendReprice() {
        var start = LocalDate.of(2030, 1, 4);
        var d07 = LocalDate.of(2030, 1, 7);
        var d14 = LocalDate.of(2030, 1, 14);
        var end = LocalDate.of(2031, 1, 4);
        var calendar = synthetic(start, d07, d14, end);

        var trHistory = McftrHistory.available(start, end, List.of(
                new Point(start, "10"), new Point(d07, "10"), new Point(d14, "10"), new Point(end, "11")));
        var dividendTr = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), trHistory, List.of(),
                confirmedXirr(start, end, "0.1"), calendar);
        assertEquals("available", dividendTr.status());
        assertClose(new BigDecimal("0.1"), dividendTr.annualRate(), RATE_TOL);
        assertClose(new BigDecimal("0"), dividendTr.deltaPercentagePoints(), PP_TOL);
        assertEquals(0, dividendTr.points().getLast().value().compareTo(new BigDecimal("110")));

        var finalOutflow = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), trHistory,
                List.of(new ExternalFlow(end, LocalTime.of(19, 30), new BigDecimal("-20"))),
                confirmedXirr(start, end, "0.1"), calendar);
        assertEquals("available", finalOutflow.status());
        assertClose(new BigDecimal("0.1"), finalOutflow.annualRate(), RATE_TOL);
        assertEquals(0, finalOutflow.points().getLast().value().compareTo(new BigDecimal("90")));

        var repriceHistory = McftrHistory.available(start, end, List.of(
                new Point(start, "10"), new Point(d07, "10"), new Point(d14, "12"), new Point(end, "12")));
        var weekendReprice = McftrBenchmarkModel.evaluate(start, end, new BigDecimal("100"), repriceHistory,
                List.of(
                        new ExternalFlow(d07, LocalTime.of(11, 20), new BigDecimal("40")),
                        new ExternalFlow(LocalDate.of(2030, 1, 12), LocalTime.of(12, 0), new BigDecimal("-20"))),
                confirmedXirr(start, end, "0.16650339406591156413"), calendar);
        assertEquals("available", weekendReprice.status());
        assertClose(new BigDecimal("0.23309893209971549181"), weekendReprice.annualRate(), RATE_TOL);
        assertClose(new BigDecimal("-6.659553803380392768"), weekendReprice.deltaPercentagePoints(), PP_TOL);
        assertEquals(0, weekendReprice.points().getLast().value().compareTo(new BigDecimal("148")));
    }

    @Test
    void enforcesRealMoexCalendarHolidaysWorkingSaturdaysAndFailureContracts() {
        // Working Saturday 2025-11-01 trades; 2025-11-02 (Sun) and 2025-11-04 (holiday) are closed.
        var start = LocalDate.of(2025, 10, 31);
        var nov1 = LocalDate.of(2025, 11, 1);
        var nov3 = LocalDate.of(2025, 11, 3);
        var nov5 = LocalDate.of(2025, 11, 5);
        var holidayHistory = McftrHistory.available(start, nov5, List.of(
                new Point(start, "100"), new Point(nov1, "102"), new Point(nov3, "104"), new Point(nov5, "110")));
        var validHolidayWindow = McftrBenchmarkModel.evaluate(start, nov5, new BigDecimal("1000"),
                holidayHistory, List.of(), confirmedXirr(start, nov5, "0.5"));
        assertEquals("available", validHolidayWindow.status());
        assertEquals(6, validHolidayWindow.points().size());

        // Missing expected Tuesday 2025-11-11 -> missing_expected_close.
        var d10 = LocalDate.of(2025, 11, 10);
        var d12 = LocalDate.of(2025, 11, 12);
        var missingWeekday = McftrBenchmarkModel.evaluate(d10, d12, new BigDecimal("1000"),
                McftrHistory.available(d10, d12, List.of(new Point(d10, "100"), new Point(d12, "101"))),
                List.of(), confirmedXirr(d10, d12, "0.5"));
        assertEquals("unavailable", missingWeekday.status());
        assertEquals("missing_expected_close", missingWeekday.reason());

        // Weekend boundary returns boundary_not_trading plus narrowed valid suggestions.
        var sat = LocalDate.of(2025, 11, 8);
        var fri = LocalDate.of(2025, 11, 14);
        var sun = LocalDate.of(2025, 11, 16);
        var boundaryHistory = McftrHistory.available(sat, sun, List.of(
                new Point(d10, "100"), new Point(LocalDate.of(2025, 11, 11), "101"),
                new Point(d12, "102"), new Point(LocalDate.of(2025, 11, 13), "103"),
                new Point(fri, "104")));
        var nonTradingBoundary = McftrBenchmarkModel.evaluate(sat, sun, new BigDecimal("1000"),
                boundaryHistory, List.of(), confirmedXirr(sat, sun, "0.2"));
        assertEquals("unavailable", nonTradingBoundary.status());
        assertEquals("boundary_not_trading", nonTradingBoundary.reason());
        assertEquals(d10, nonTradingBoundary.suggestedFrom());
        assertEquals(fri, nonTradingBoundary.suggestedThrough());

        // Shorting / overdraft fails with benchmark_funding.
        var overdraw = McftrBenchmarkModel.evaluate(d10, d12, new BigDecimal("100"),
                McftrHistory.available(d10, d12, List.of(
                        new Point(d10, "10"), new Point(LocalDate.of(2025, 11, 11), "10"), new Point(d12, "10"))),
                List.of(new ExternalFlow(LocalDate.of(2025, 11, 11), LocalTime.of(12, 0), new BigDecimal("-120"))),
                confirmedXirr(d10, d12, "0"));
        assertEquals("unavailable", overdraw.status());
        assertEquals("benchmark_funding", overdraw.reason());

        // Nonpositive opening fails with nonpositive_benchmark_opening.
        var zeroOpen = McftrBenchmarkModel.evaluate(d10, d12, BigDecimal.ZERO,
                McftrHistory.available(d10, d12, List.of(
                        new Point(d10, "10"), new Point(LocalDate.of(2025, 11, 11), "10"), new Point(d12, "10"))),
                List.of(), new Xirr("unavailable", "no_root", "confirmed", d10, d12, "RUB", "ACT/365F", null, null));
        assertEquals("unavailable", zeroOpen.status());
        assertEquals("nonpositive_benchmark_opening", zeroOpen.reason());

        // Portfolio unavailable root preserves portfolio:<reason>.
        var portFailed = McftrBenchmarkModel.evaluate(d10, d12, new BigDecimal("100"),
                McftrHistory.available(d10, d12, List.of(
                        new Point(d10, "10"), new Point(LocalDate.of(2025, 11, 11), "10"), new Point(d12, "11"))),
                List.of(), new Xirr("unavailable", "ambiguous_roots", "confirmed", d10, d12, "RUB", "ACT/365F", null, null));
        assertEquals("unavailable", portFailed.status());
        assertEquals("portfolio:ambiguous_roots", portFailed.reason());
    }

    private static SessionCalendar synthetic(LocalDate... tradingDays) {
        var set = Map.ofEntries(
                Map.entry(tradingDays[0], LocalTime.of(18, 50)),
                Map.entry(tradingDays[1], LocalTime.of(18, 50)),
                Map.entry(tradingDays[2], LocalTime.of(18, 50)),
                Map.entry(tradingDays[3], LocalTime.of(18, 50)));
        return SessionCalendar.synthetic(set);
    }

    private static Xirr confirmedXirr(LocalDate from, LocalDate through, String rate) {
        return new Xirr("confirmed", null, "confirmed", from, through, "RUB", "ACT/365F", rate, "0");
    }

    private static void assertClose(BigDecimal expected, BigDecimal actual, BigDecimal tolerance) {
        assertNotNull(actual);
        assertTrue(expected.subtract(actual).abs().compareTo(tolerance) <= 0,
                () -> "expected=" + expected + " actual=" + actual + " tol=" + tolerance);
    }
}