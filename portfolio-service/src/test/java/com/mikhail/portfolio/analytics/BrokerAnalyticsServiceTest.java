package com.mikhail.portfolio.analytics;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.McftrHistory;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.events.BrokerImportInbox;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Сквозной расчёт аналитики выбранного брокерского источника на полном наборе: пополнение, покупки акции,
 * облигации и фонда, продажа, вывод, дивиденд, купон, налог и комиссия.
 */
class BrokerAnalyticsServiceTest {
    private static final ZoneId MOSCOW = MarketCalendar.MOSCOW;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-10T12:00:00Z"), MOSCOW);
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 10);
    private static final long OWNER = 42;
    private static final UUID ACCOUNT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private final BrokerConnections connections = mock(BrokerConnections.class);
    private final MarketDataClient market = mock(MarketDataClient.class);
    private final ExchangeRateProvider rates = mock(ExchangeRateProvider.class);
    private final BrokerAnalyticsService service = new BrokerAnalyticsService(connections, market, rates, CLOCK);

    private static BrokerImportInbox.SourceFact fact(String type, String day, String amount, String ticker,
                                                     String figi, String instrumentType, String quantity,
                                                     String commission) {
        return new BrokerImportInbox.SourceFact(UUID.randomUUID(), type, "OPERATION_STATE_EXECUTED",
                day + "T10:00:00Z", figi, ticker, ticker, instrumentType, quantity, null, null,
                amount == null ? null : new BrokerImportInbox.SourceMoney(amount, "RUB"),
                commission == null ? null : new BrokerImportInbox.SourceMoney(commission, "RUB"));
    }

    private static List<BrokerImportInbox.SourceFact> fullHistory() {
        return List.of(
                fact("OPERATION_TYPE_INPUT", "2026-06-01", "100000", null, null, null, null, null),
                fact("OPERATION_TYPE_BUY", "2026-06-02", "-30000", "SBER", "E8FIXTURE001", "share", "100", "10"),
                fact("OPERATION_TYPE_BUY", "2026-06-03", "-10000", "OFZ", "E8FIXTURE002", "bond", "10", null),
                fact("OPERATION_TYPE_BUY", "2026-06-04", "-20000", "TMOS", "E8FIXTURE003", "etf", "5", null),
                fact("OPERATION_TYPE_DIVIDEND", "2026-06-05", "500", "SBER", "E8FIXTURE001", "share", null, null),
                fact("OPERATION_TYPE_SELL", "2026-06-08", "6400", "SBER", "E8FIXTURE001", "share", "20", null),
                fact("OPERATION_TYPE_OUTPUT", "2026-06-09", "-5000", null, null, null, null, null),
                fact("OPERATION_TYPE_COUPON", "2026-06-09", "300", "OFZ", "E8FIXTURE002", "bond", null, null),
                fact("OPERATION_TYPE_DIVIDEND_TAX", "2026-06-10", "-50", "SBER", "E8FIXTURE001", "share", null, null));
    }

    private static BrokerPortfolio snapshot() {
        return new BrokerPortfolio("2026-06-10T12:00:00Z", List.of(
                new BrokerPortfolio.Position("E8FIXTURE001", "SBER", "share", "80", "330", null, "26400", "Сбер"),
                new BrokerPortfolio.Position("E8FIXTURE002", "OFZ", "bond", "10", "1022.34", "12.34", "10223.40", "ОФЗ"),
                new BrokerPortfolio.Position("E8FIXTURE003", "TMOS", "etf", "5", "4100", null, "20500", "Фонд")),
                "26400", "10223.40", "20500", "99273.40", "42150", "2026-06-10T12:00:00Z", false);
    }

    private static MarketDataCandle shareCandle(LocalDate day, String close, String ticker, String figi, String isin,
                                                String kind) {
        var price = new BigDecimal(close);
        var identity = new InstrumentIdentity(ticker + "-uid", ticker + "-uid", figi, isin, "TQBR", kind);
        return new MarketDataCandle(day, price, price, price, price, 100L, "RUB", "moex-iss", identity, null,
                day.atTime(18, 0).atZone(MOSCOW).toInstant(), price);
    }

    private static MarketDataCandle bondCandle(LocalDate day, String cleanPercent, String aci) {
        var bond = new BondPrice(new BigDecimal(cleanPercent), new BigDecimal("1000"), new BigDecimal(aci), day);
        var identity = new InstrumentIdentity("OFZ-uid", "OFZ-uid", "E8FIXTURE002", "RU000A1038V6", "TQOB", "bond");
        return new MarketDataCandle(day, null, null, null, null, 100L, "RUB", "moex-iss", identity, bond,
                day.atTime(18, 0).atZone(MOSCOW).toInstant(), bond.dirtyPrice());
    }

    private void stubMarketData(boolean withFundSeries) {
        when(market.instrumentInfo("SBER", null)).thenReturn(Optional.of(new InstrumentInfo("SBER", "Сбер",
                "RU0009029540", "RUB", 1, "moex-iss",
                new InstrumentIdentity("SBER-uid", "SBER-uid", "E8FIXTURE001", "RU0009029540", "TQBR", "share"))));
        when(market.instrumentInfo("OFZ", null)).thenReturn(Optional.of(new InstrumentInfo("OFZ", "ОФЗ",
                "RU000A1038V6", "RUB", 1, "moex-iss",
                new InstrumentIdentity("OFZ-uid", "OFZ-uid", "E8FIXTURE002", "RU000A1038V6", "TQOB", "bond"))));
        when(market.instrumentInfo("TMOS", null)).thenReturn(Optional.of(new InstrumentInfo("TMOS", "Фонд",
                "RU000A101X76", "RUB", 1, "moex-iss",
                new InstrumentIdentity("TMOS-uid", "TMOS-uid", "E8FIXTURE003", "RU000A101X76", "TQTF", "etf"))));

        var sber = new ArrayList<MarketDataCandle>();
        sber.add(shareCandle(LocalDate.of(2026, 6, 1), "300", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 2), "300", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 3), "305", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 4), "310", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 5), "315", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 8), "320", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(LocalDate.of(2026, 6, 9), "325", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        sber.add(shareCandle(TODAY, "330", "SBER", "E8FIXTURE001", "RU0009029540", "share"));
        when(market.issueHistory(eq("SBER"), eq("RU0009029540"), any(), any())).thenReturn(Optional.of(sber));

        var ofz = new ArrayList<MarketDataCandle>();
        for (var day : List.of("2026-06-01", "2026-06-02", "2026-06-03", "2026-06-04", "2026-06-05", "2026-06-08",
                "2026-06-09")) {
            ofz.add(bondCandle(LocalDate.parse(day), "100.00", "10.00"));
        }
        ofz.add(bondCandle(TODAY, "101.00", "12.34"));
        when(market.issueHistory(eq("OFZ"), eq("RU000A1038V6"), any(), any())).thenReturn(Optional.of(ofz));

        if (withFundSeries) {
            var tmos = new ArrayList<MarketDataCandle>();
            for (var day : List.of("2026-06-01", "2026-06-02", "2026-06-03", "2026-06-04", "2026-06-05", "2026-06-08",
                    "2026-06-09")) {
                tmos.add(shareCandle(LocalDate.parse(day), "4000", "TMOS", "E8FIXTURE003", "RU000A101X76", "etf"));
            }
            tmos.add(shareCandle(TODAY, "4100", "TMOS", "E8FIXTURE003", "RU000A101X76", "etf"));
            when(market.issueHistory(eq("TMOS"), eq("RU000A101X76"), any(), any())).thenReturn(Optional.of(tmos));
        } else {
            when(market.issueHistory(eq("TMOS"), eq("RU000A101X76"), any(), any())).thenReturn(Optional.empty());
        }

        // Поведение market-data-service: история MCFTR доступна только по завершённые сессии (through < today).
        when(market.mcftrHistory(any(), any())).thenAnswer(invocation -> {
            LocalDate from = invocation.getArgument(0);
            LocalDate through = invocation.getArgument(1);
            if (!through.isBefore(TODAY) || from.isAfter(through)) {
                return McftrHistory.unavailable("mcftr_coverage_unproven");
            }
            var points = new ArrayList<McftrHistory.Point>();
            for (var day : from.datesUntil(through.plusDays(1)).toList()) {
                points.add(new McftrHistory.Point(day, "3000"));
            }
            return McftrHistory.available(from, through, points);
        });
    }

    private void given(List<BrokerImportInbox.SourceFact> facts, BrokerPortfolio snapshot) {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(snapshot);
        when(connections.sourceData(OWNER, ACCOUNT))
                .thenReturn(new BrokerConnections.SourceData(facts, java.time.OffsetDateTime.parse("2026-06-10T12:00:00Z")));
    }

    @Test
    void fullHistoryProducesFlowsPayoutsResultSeriesXirrAndBenchmark() {
        stubMarketData(true);
        given(fullHistory(), snapshot());

        var analytics = service.analytics(OWNER, ACCOUNT, "ALL");

        assertThat(analytics.status()).isEqualTo("available");
        assertThat(analytics.from()).isEqualTo(LocalDate.of(2026, 6, 1));
        assertThat(analytics.to()).isEqualTo(TODAY);
        assertThat(analytics.current().status()).isEqualTo("available");
        assertThat(analytics.current().totalRub()).isEqualTo("99273.40");
        assertThat(analytics.portfolio()).isEqualTo(snapshot());

        assertThat(analytics.flows().depositsRub()).isEqualTo("100000");
        assertThat(analytics.flows().depositsCount()).isEqualTo(1);
        assertThat(analytics.flows().withdrawalsRub()).isEqualTo("5000");
        assertThat(analytics.flows().withdrawalsCount()).isEqualTo(1);
        assertThat(analytics.flows().netInvestedRub()).isEqualTo("95000");
        assertThat(analytics.flows().investedBeforeRub()).isEqualTo("0");

        assertThat(analytics.payouts().dividendsRub()).isEqualTo("500");
        assertThat(analytics.payouts().couponsRub()).isEqualTo("300");
        assertThat(analytics.expenses().taxesRub()).isEqualTo("50");
        assertThat(analytics.expenses().commissionsRub()).isEqualTo("10");
        assertThat(analytics.monthlyPayouts()).singleElement()
                .satisfies(month -> {
                    assertThat(month.month()).isEqualTo("2026-06");
                    assertThat(month.dividendsRub()).isEqualTo("500");
                    assertThat(month.couponsRub()).isEqualTo("300");
                });

        // P = Vкон − Vнач − (пополнения − выводы); процент — Modified Dietz.
        assertThat(new BigDecimal(analytics.result().profitRub())).isEqualByComparingTo("4273.40");
        assertThat(new BigDecimal(analytics.result().profitPercent())).isEqualByComparingTo("4.77");
        assertThat(analytics.result().startValueRub()).isEqualTo("0");
        assertThat(new BigDecimal(analytics.result().endValueRub())).isEqualByComparingTo("99273.40");
        assertThat(new BigDecimal(analytics.result().dayChangeRub())).isEqualByComparingTo("973.40");
        assertThat(new BigDecimal(analytics.result().dayChangePercent())).isEqualByComparingTo("0.99");
        assertThat(analytics.result().dayBasisDate()).isEqualTo("2026-06-09");

        assertThat(analytics.valueSeries()).hasSize(10);
        assertThat(analytics.valueSeries().get(4).date()).isEqualTo(LocalDate.of(2026, 6, 5));
        assertThat(new BigDecimal(analytics.valueSeries().get(4).value())).isEqualByComparingTo("102100");
        assertThat(new BigDecimal(analytics.valueSeries().getLast().value())).isEqualByComparingTo("99273.40");
        assertThat(new BigDecimal(analytics.investedSeries().getFirst().value())).isEqualByComparingTo("100000");
        assertThat(new BigDecimal(analytics.investedSeries().getLast().value())).isEqualByComparingTo("95000");
        assertThat(new BigDecimal(analytics.profitSeries().getFirst().value())).isEqualByComparingTo("0");
        assertThat(new BigDecimal(analytics.profitSeries().getLast().value())).isEqualByComparingTo("4273.40");

        assertThat(analytics.structure()).hasSize(3);
        assertThat(new BigDecimal(analytics.structureBaseRub())).isEqualByComparingTo("57123.40");
        assertThat(analytics.classes()).hasSize(4);
        assertThat(new BigDecimal(analytics.classesBaseRub())).isEqualByComparingTo("99273.40");

        assertThat(analytics.xirr().status()).isEqualTo("confirmed");
        assertThat(analytics.xirr().reason()).isNull();
        assertThat(analytics.xirr().annualRate()).isNotNull();
        assertThat(analytics.benchmark().status()).isEqualTo("available");
        assertThat(analytics.benchmark().indexAnnualRate()).isNotNull();
        assertThat(analytics.benchmark().deltaPercentagePoints()).isNotNull();
        assertThat(analytics.benchmark().points()).isNotEmpty();
        // Сегодняшний close не подтверждён: сравнение идёт по вчера, с той же оценкой портфеля на эту дату.
        assertThat(analytics.xirr().through()).isEqualTo(TODAY);
        assertThat(analytics.benchmark().through()).isEqualTo(TODAY.minusDays(1));
        assertThat(analytics.benchmark().portfolio().through()).isEqualTo(TODAY.minusDays(1));
    }

    @Test
    void historyWithoutOpeningDepositDoesNotInventZeroStart() {
        stubMarketData(true);
        given(fullHistory().subList(1, fullHistory().size()), snapshot());

        var analytics = service.analytics(OWNER, ACCOUNT, "ALL");

        assertThat(analytics.reasons()).contains("unconfirmed_start");
        // Ряды не выдумываются: точки остаются с конкретной причиной, без нулевого старта.
        assertThat(analytics.valueSeries()).isNotEmpty();
        assertThat(analytics.valueSeries()).allSatisfy(point -> {
            assertThat(point.value()).isNull();
            assertThat(point.reason()).isEqualTo("unconfirmed_start");
        });
        assertThat(analytics.result().reason()).isEqualTo("unconfirmed_start");
        assertThat(analytics.xirr().status()).isEqualTo("unavailable");
        assertThat(analytics.benchmark().status()).isEqualTo("unavailable");
        // Потоки и выплаты остаются доступными: они считаются по фактам, а не по оценке.
        assertThat(analytics.flows().withdrawalsRub()).isEqualTo("5000");
        assertThat(analytics.payouts().dividendsRub()).isEqualTo("500");
    }

    @Test
    void missingSeriesDoesNotZeroOtherSeriesAndKeepsConcreteReason() {
        stubMarketData(false);
        given(fullHistory(), snapshot());

        var analytics = service.analytics(OWNER, ACCOUNT, "ALL");

        var byDate = analytics.valueSeries().stream()
                .collect(java.util.stream.Collectors.toMap(BrokerAnalyticsModel.Point::date, point -> point));
        // До появления фонда в портфеле остальные серии дают подтверждённую оценку.
        assertThat(new BigDecimal(byDate.get(LocalDate.of(2026, 6, 3)).value())).isEqualByComparingTo("100600");
        // С даты покупки фонда без свечи день помечен конкретной причиной, а не нулём.
        assertThat(byDate.get(LocalDate.of(2026, 6, 4)).value()).isNull();
        assertThat(byDate.get(LocalDate.of(2026, 6, 4)).reason()).isEqualTo("missing_close");
        // Текущее состояние берётся из снимка и от исторической серии не зависит.
        assertThat(new BigDecimal(byDate.get(TODAY).value())).isEqualByComparingTo("99273.40");
        assertThat(analytics.structure()).hasSize(3);
        assertThat(analytics.current().status()).isEqualTo("available");
    }

    @Test
    void revokedSourceReturnsNothing() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(snapshot());
        when(connections.sourceData(OWNER, ACCOUNT)).thenReturn(null);

        var analytics = service.analytics(OWNER, ACCOUNT, "MONTH");

        assertThat(analytics.status()).isEqualTo("unavailable");
        assertThat(analytics.reasons()).contains("source_unavailable");
        assertThat(analytics.current().holdings()).isEmpty();
        assertThat(analytics.valueSeries()).isEmpty();
    }

    @Test
    void snapshotFailureKeepsIndependentHistory() {
        stubMarketData(true);
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenThrow(new IllegalStateException("revoked"));
        when(connections.sourceData(OWNER, ACCOUNT))
                .thenReturn(new BrokerConnections.SourceData(fullHistory(), null));

        var analytics = service.analytics(OWNER, ACCOUNT, "ALL");

        assertThat(analytics.current().status()).isEqualTo("unavailable");
        assertThat(analytics.flows().depositsRub()).isEqualTo("100000");
        assertThat(analytics.valueSeries()).isNotEmpty();
    }

    @Test
    void periodFilterDoesNotCutStateAndReportsExactBoundaries() {
        stubMarketData(true);
        given(fullHistory(), snapshot());

        var analytics = service.analytics(OWNER, ACCOUNT, "MONTH");

        assertThat(analytics.from()).isEqualTo(LocalDate.of(2026, 6, 1));
        assertThat(analytics.to()).isEqualTo(TODAY);
        assertThat(analytics.period()).isEqualTo("MONTH");
        assertThat(analytics.valueSeries()).hasSize(10);
    }

    @Test
    void revocationDuringMarketReadCannotReturnAnEarlierSnapshot() {
        stubMarketData(true);
        var revoked = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenAnswer(i -> revoked.get() ? null : snapshot());
        when(connections.sourceData(OWNER, ACCOUNT)).thenAnswer(i -> revoked.get() ? null
                : new BrokerConnections.SourceData(fullHistory(), null));
        when(connections.sourceSelection(OWNER, ACCOUNT)).thenAnswer(i -> revoked.get() ? null : ACCOUNT);
        org.mockito.Mockito.doAnswer(i -> {
            revoked.set(true);
            return McftrHistory.unavailable("missing_expected_close");
        }).when(market).mcftrHistory(any(), any());
        var result = service.analytics(OWNER, ACCOUNT, "ALL");
        assertThat(revoked).isTrue();
        assertThat(result.current().holdings()).as("no earlier holdings after revocation").isEmpty();
        assertThat(result.portfolio()).isNull();
    }

    @Test
    void firstDepositInSavedWindowDoesNotProveThatTheAccountWasEmpty() {
        given(List.of(fact("OPERATION_TYPE_INPUT", "2026-06-05", "5000", null, null, null, null, null)), snapshot());
        var result = service.analytics(OWNER, ACCOUNT, "ALL");
        assertThat(result.current().holdings()).hasSize(3);
        assertThat(result.result().profitRub()).as("existing holdings cannot be treated as profit").isNull();
    }

    @Test
    void missingExternalFlowAmountInvalidatesDependentResult() {
        var missingAmount = fact("OPERATION_TYPE_INPUT", "2026-06-05", null, null, null, null, null, null);
        given(List.of(fact("OPERATION_TYPE_INPUT", "2026-06-01", "100000", null, null, null, null, null), missingAmount),
                snapshot());
        var result = service.analytics(OWNER, ACCOUNT, "ALL");
        assertThat(result.reasons()).contains("missing_fx");
        assertThat(result.result().profitRub()).as("unknown flow was silently counted as zero").isNull();
    }

    @Test
    void contradictoryExternalFlowSignInvalidatesDependentResult() {
        given(List.of(
                fact("OPERATION_TYPE_INPUT", "2026-06-01", "100000", null, null, null, null, null),
                fact("OPERATION_TYPE_INPUT", "2026-06-05", "-5000", null, null, null, null, null)), snapshot());
        var result = service.analytics(OWNER, ACCOUNT, "ALL");
        assertThat(result.reasons()).contains("flow_sign_mismatch");
        assertThat(result.result().profitRub()).isNull();
        assertThat(result.result().profitPercent()).isNull();
    }

    @Test
    void missingCloseOnExpectedTradingDayIsNotYesterdaysPrice() {
        stubMarketData(true);
        given(fullHistory(), snapshot());
        var day = LocalDate.of(2026, 6, 3);
        when(market.issueHistory(eq("SBER"), eq("RU0009029540"), any(), any())).thenReturn(Optional.of(List.of(
                shareCandle(day.minusDays(1), "300", "SBER", "E8FIXTURE001", "RU0009029540", "share"),
                shareCandle(day.plusDays(1), "310", "SBER", "E8FIXTURE001", "RU0009029540", "share"))));
        var result = service.analytics(OWNER, ACCOUNT, "ALL");
        var point = result.valueSeries().stream().filter(p -> p.date().equals(day)).findFirst().orElseThrow();
        assertThat(point.value()).as("missing trading-day close").isNull();
    }
}
