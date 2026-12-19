package com.mikhail.portfolio.analytics;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.marketdata.BondCouponSchedule;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.security.SessionUser;
import com.mikhail.portfolio.web.BrokerCouponScheduleController;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BrokerCouponScheduleServiceTest {
    private static final long OWNER = 10L;
    private static final long OTHER_OWNER = 20L;
    private static final UUID ACCOUNT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_ACCOUNT = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID SELECTION = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID SECOND_SELECTION = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final String ISIN = "RU000A1038V6";
    private static final String SECOND_ISIN = "RU000A1048A1";
    // 2026-06-30T21:30:00Z == 2026-07-01T00:30:00+03:00 (Москва уже июль).
    private static final Clock MOSCOW_BOUNDARY = Clock.fixed(Instant.parse("2026-06-30T21:30:00Z"), MarketCalendar.MOSCOW);

    private final BrokerConnections connections = mock(BrokerConnections.class);
    private final MarketDataClient market = mock(MarketDataClient.class);
    private final BrokerCouponScheduleService service = new BrokerCouponScheduleService(connections, market, MOSCOW_BOUNDARY);

    private void authorize(long owner, UUID account, UUID selection, String epoch, BrokerPortfolio snapshot) {
        when(connections.sourceSelection(owner, account)).thenReturn(selection);
        when(connections.sourceEpoch(owner, account)).thenReturn(epoch);
        when(connections.currentPortfolio(owner, account)).thenReturn(snapshot);
    }

    private static BrokerPortfolio oneBondPortfolio(String qty, String isin) {
        return new BrokerPortfolio("2026-06-30T21:00:00Z", List.of(
                new BrokerPortfolio.Position("FIGI-OFZ-1", "SU26238RMFS4", "bond", qty,
                        "1000", "12.50", "10125", "ОФЗ 26238", isin)),
                "0", "10125", "0", "10125", "0", "2026-06-30T21:00:00Z", false);
    }

    @Test
    void computesGrossEstimateForTenBondsDeduplicatesRepeatsAndIsolatesAccountsAndSources() {
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", oneBondPortfolio("10", ISIN));
        authorize(OWNER, OTHER_ACCOUNT, SECOND_SELECTION, SECOND_SELECTION + "|c2|1|ext-2",
                new BrokerPortfolio("2026-06-30T21:00:00Z", List.of(), "0", "0", "0", "0", "0", null, false));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(
                                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null),
                                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null)),
                        null));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 31), List.of(), null));

        var july = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(july.status()).isEqualTo("available");
        assertThat(july.asOfDate()).isEqualTo("2026-07-01");
        assertThat(july.coupons()).hasSize(1);
        var row = july.coupons().getFirst();
        assertThat(row.couponDate()).isEqualTo(LocalDate.of(2026, 7, 15));
        assertThat(row.isin()).isEqualTo(ISIN);
        assertThat(row.amountPerBond()).isEqualTo("42.50");
        assertThat(row.currency()).isEqualTo("RUB");
        assertThat(row.quantity()).isEqualTo("10");
        assertThat(row.estimatedAmount()).isEqualTo("425.00");

        var august = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 8));
        assertThat(august.status()).isEqualTo("available");
        assertThat(august.coupons()).isEmpty();

        var secondAccount = service.expectedCoupons(OWNER, OTHER_ACCOUNT, YearMonth.of(2026, 7));
        assertThat(secondAccount.status()).isEqualTo("no_bonds");
        assertThat(secondAccount.coupons()).isEmpty();

        var foreign = service.expectedCoupons(OTHER_OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(foreign.status()).isEqualTo("unavailable");
        assertThat(foreign.reason()).isEqualTo("source_unavailable");

        verify(market, times(1)).bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));
    }

    @Test
    void respectsMoscowMonthBoundaryAndNeverTreatsPastDatesAsExpected() {
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", oneBondPortfolio("10", ISIN));

        var june = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 6));
        assertThat(june.status()).isEqualTo("past_month");
        assertThat(june.coupons()).isEmpty();
        verify(market, never()).bondCoupons(eq(ISIN), any(), any());

        // Если поставщик вернул 30 июня при текущем московском дне 1 июля, дата отбрасывается.
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(
                                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 6, 30), "42.50", "RUB", null),
                                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 1), "42.50", "RUB", null)),
                        null));

        var july = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(july.coupons()).extracting(BrokerCouponScheduleService.Item::couponDate)
                .containsExactly(LocalDate.of(2026, 7, 1));
    }

    @Test
    void distinguishesUnknownAmountUnknownQuantitySnapshotFailureProviderFailureAndUnresolvedTicker() {
        // Неизвестная сумма (плавающий купон) и неизвестное количество.
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", new BrokerPortfolio("2026-07-01T00:00:00Z", List.of(
                new BrokerPortfolio.Position("FIGI-1", "B1", "bond", "5", null, null, null, "Облигация 1", ISIN),
                new BrokerPortfolio.Position("FIGI-2", "B2", "bond", null, null, null, null, "Облигация 2", SECOND_ISIN)),
                null, null, null, null, null, null, false));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "partial", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 10), null, "RUB", "unknown_amount")),
                        "unknown_amount"));
        when(market.bondCoupons(SECOND_ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(SECOND_ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(new BondCouponSchedule.Coupon(SECOND_ISIN, LocalDate.of(2026, 7, 12), "15.00", "CNY", null)),
                        null));

        var partial = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(partial.status()).isEqualTo("partial");
        assertThat(partial.coupons()).hasSize(2);
        assertThat(partial.coupons().get(0).amountPerBond()).isNull();
        assertThat(partial.coupons().get(0).estimatedAmount()).isNull();
        assertThat(partial.coupons().get(1).amountPerBond()).isEqualTo("15.00");
        assertThat(partial.coupons().get(1).currency()).isEqualTo("CNY");
        assertThat(partial.coupons().get(1).quantity()).isNull();
        assertThat(partial.coupons().get(1).estimatedAmount()).isNull();

        // Сбой снимка.
        org.mockito.Mockito.doThrow(new IllegalStateException("timeout")).when(connections).currentPortfolio(OWNER, ACCOUNT);
        var noSnapshot = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(noSnapshot.status()).isEqualTo("unavailable");
        assertThat(noSnapshot.reason()).isEqualTo("snapshot_unavailable");

        // Сбой поставщика при рабочем снимке.
        org.mockito.Mockito.doReturn(oneBondPortfolio("10", ISIN)).when(connections).currentPortfolio(OWNER, ACCOUNT);
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(BondCouponSchedule.unavailable(ISIN, "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31), "moex_unavailable"));
        var providerDown = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(providerDown.status()).isEqualTo("unavailable");
        assertThat(providerDown.reason()).isEqualTo("schedule_unavailable");

        // Без ISIN и без подтверждённого FIGI у метаданных тикер не используется для догадки.
        org.mockito.Mockito.doReturn(oneBondPortfolio("10", null)).when(connections).currentPortfolio(OWNER, ACCOUNT);
        when(market.instrumentInfo("SU26238RMFS4", null)).thenReturn(Optional.of(new InstrumentInfo(
                "SU26238RMFS4", "ОФЗ", ISIN, "RUB", 1, "moex-iss",
                new InstrumentIdentity("SU26238RMFS4", null, null, ISIN, "TQOB", "bond"))));
        var unresolved = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));
        assertThat(unresolved.status()).isEqualTo("partial");
        assertThat(unresolved.coupons()).isEmpty();
        assertThat(unresolved.issues()).extracting(BrokerCouponScheduleService.Issue::reason)
                .containsExactly("isin_unavailable");
    }

    @Test
    void revocationDuringScheduleReadReturnsHttp404WithoutOldCoupons() throws Exception {
        var revoked = new AtomicBoolean(false);
        when(connections.sourceSelection(OWNER, ACCOUNT)).thenAnswer(inv -> revoked.get() ? null : SELECTION);
        when(connections.sourceEpoch(OWNER, ACCOUNT)).thenAnswer(inv -> revoked.get() ? null : SELECTION + "|c1|1|ext-1");
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenAnswer(inv -> revoked.get() ? null : oneBondPortfolio("10", ISIN));
        when(market.bondCoupons(eq(ISIN), any(), any())).thenAnswer(inv -> {
            revoked.set(true);
            return new BondCouponSchedule(ISIN, "available", "moex-iss",
                    LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                    List.of(new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null)),
                    null);
        });

        var mvc = MockMvcBuilders.standaloneSetup(new BrokerCouponScheduleController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        var ctx = SecurityContextHolder.getContext();
        try {
            ctx.setAuthentication(new UsernamePasswordAuthenticationToken(
                    new SessionUser(OWNER, "fixture@invalid", "unused"), null, List.of()));
            mvc.perform(get("/api/broker-connections/" + ACCOUNT + "/expected-coupons").param("month", "2026-07"))
                    .andExpect(status().isNotFound());
            assertThat(revoked).isTrue();
            mvc.perform(get("/api/broker-connections/" + ACCOUNT + "/expected-coupons").param("month", "2026-13"))
                    .andExpect(status().isBadRequest());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void validResponsePassesThroughControllerWithNoStoreHeader() throws Exception {
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", oneBondPortfolio("10", ISIN));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null)),
                        null));

        var mvc = MockMvcBuilders.standaloneSetup(new BrokerCouponScheduleController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        var ctx = SecurityContextHolder.getContext();
        try {
            ctx.setAuthentication(new UsernamePasswordAuthenticationToken(
                    new SessionUser(OWNER, "fixture@invalid", "unused"), null, List.of()));
            mvc.perform(get("/api/broker-connections/" + ACCOUNT + "/expected-coupons").param("month", "2026-07"))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                            .string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.coupons[0].amountPerBond").value("42.50"))
                    .andExpect(jsonPath("$.coupons[0].estimatedAmount").value("425.00"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void deduplicatesRepeatedFallbackLookupsForSameFigi() {
        var repeated = new BrokerPortfolio("2026-07-01T00:00:00Z", List.of(
                new BrokerPortfolio.Position("FIGI-DUP", "OFZDUP", "bond", "4", null, null, null, "ОФЗ дубль", null),
                new BrokerPortfolio.Position("FIGI-DUP", "OFZDUP", "bond", "6", null, null, null, "ОФЗ дубль", null)),
                null, null, null, null, null, null, false);
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", repeated);
        when(market.instrumentInfo("OFZDUP", null)).thenReturn(Optional.of(new InstrumentInfo(
                "OFZDUP", "ОФЗ дубль", ISIN, "RUB", 1, "t-invest",
                new InstrumentIdentity("uid-dup", "uid-dup", "FIGI-DUP", ISIN, "TQOB", "bond"))));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31)))
                .thenReturn(new BondCouponSchedule(ISIN, "available", "moex-iss",
                        LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                        List.of(new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null)),
                        null));

        var result = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));

        assertThat(result.status()).isEqualTo("available");
        assertThat(result.coupons()).hasSize(1);
        assertThat(result.coupons().getFirst().quantity()).isEqualTo("10");
        assertThat(result.coupons().getFirst().estimatedAmount()).isEqualTo("425.00");
        verify(market, times(1)).instrumentInfo("OFZDUP", null);
        verify(market, times(1)).bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));
    }

    @Test
    void stopsAfterDeadlineAndReportsUncheckedBonds() {
        var ticks = new java.util.concurrent.atomic.AtomicLong(0);
        var limited = new BrokerCouponScheduleService(connections, market, MOSCOW_BOUNDARY,
                java.time.Duration.ofNanos(10), ticks::get);
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1", new BrokerPortfolio("2026-07-01T00:00:00Z", List.of(
                new BrokerPortfolio.Position("FIGI-1", "B1", "bond", "10", null, null, null, "Облигация 1", ISIN),
                new BrokerPortfolio.Position("FIGI-2", "B2", "bond", "5", null, null, null, "Облигация 2", SECOND_ISIN)),
                null, null, null, null, null, null, false));
        when(market.bondCoupons(ISIN, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31))).thenAnswer(inv -> {
            ticks.set(20);
            return new BondCouponSchedule(ISIN, "available", "moex-iss",
                    LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31),
                    List.of(new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 7, 15), "42.50", "RUB", null)),
                    null);
        });

        var result = limited.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));

        assertThat(result.status()).isEqualTo("partial");
        assertThat(result.coupons()).hasSize(1);
        assertThat(result.issues()).extracting(BrokerCouponScheduleService.Issue::isin, BrokerCouponScheduleService.Issue::reason)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(SECOND_ISIN, "deadline_exceeded"));
        verify(market, never()).bondCoupons(eq(SECOND_ISIN), any(), any());
    }

    @Test
    void stopsAfterScheduleLookupLimitAndReportsUncheckedBonds() {
        var positions = java.util.stream.IntStream.range(0, 22)
                .mapToObj(i -> {
                    String isin = String.format("RU000A10%03d%d", i, i % 10);
                    return new BrokerPortfolio.Position("FIGI-" + i, "B" + i, "bond", "1", null, null, null, "Бонд " + i, isin);
                })
                .toList();
        authorize(OWNER, ACCOUNT, SELECTION, SELECTION + "|c1|1|ext-1",
                new BrokerPortfolio("2026-07-01T00:00:00Z", positions, null, null, null, null, null, null, false));
        when(market.bondCoupons(any(), any(), any())).thenAnswer(inv -> new BondCouponSchedule(
                inv.getArgument(0), "available", "moex-iss", inv.getArgument(1), inv.getArgument(2), List.of(), null));

        var result = service.expectedCoupons(OWNER, ACCOUNT, YearMonth.of(2026, 7));

        assertThat(result.status()).isEqualTo("partial");
        assertThat(result.issues()).hasSize(2);
        assertThat(result.issues()).extracting(BrokerCouponScheduleService.Issue::reason)
                .containsOnly("lookup_limit_exceeded");
        verify(market, times(20)).bondCoupons(any(), any(), any());
    }
}
