package com.mikhail.portfolio.analytics;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Event;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Facts;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Instrument;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Money;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Scope;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LedgerFinancialsTest {
    private static final LocalDate D0 = LocalDate.of(2026, 2, 1);

    @Test
    void bondAmortizationRedemptionAndCouponRecoveryFollowE04cAccounting() {
        UUID depOp = UUID.randomUUID();
        UUID buyOp = UUID.randomUUID();
        UUID cpnOp = UUID.randomUUID();
        UUID amortOp = UUID.randomUUID();
        UUID amortCashOp = UUID.randomUUID();
        UUID redOp = UUID.randomUUID();
        UUID redCashOp = UUID.randomUUID();

        var instruments = List.of(new Instrument(1L, "OFZ-F01", "RU000A101FH6", "RUB"));
        var events = List.of(
                new Event(buyOp, 1L, "BUY", D0.plusDays(1), bd("3"), null, bd("1000"), "RUB",
                        null, null, false, D0.plusDays(2), D0.plusDays(2)),
                new Event(amortOp, 1L, "AMORTIZATION", D0.plusDays(5), BigDecimal.ZERO, bd("1000"), bd("666.67"), "RUB",
                        null, null, false, null, D0.plusDays(6), amortCashOp),
                new Event(redOp, 1L, "REDEMPTION", D0.plusDays(8), bd("-3"), bd("666.67"), BigDecimal.ZERO, "RUB",
                        null, null, false, D0.plusDays(9), D0.plusDays(9), redCashOp));
        var money = List.of(
                new Money(depOp, "DEPOSIT", "CASH", "RUB", bd("4000"), D0, true, false, false),
                new Money(buyOp, "BOND_EVENT", "CASH", "RUB", bd("-2954.535"), D0.plusDays(2), true, false, false),
                new Money(buyOp, "BOND_EVENT", "ACCRUED_INTEREST", "RUB", bd("-37.035"), D0.plusDays(2), false, false, false),
                new Money(buyOp, "BOND_EVENT", "FEE", "RUB", bd("-1.23"), D0.plusDays(2), true, false, false),
                new Money(cpnOp, "COUPON", "CASH", "RUB", bd("99.99"), D0.plusDays(4), true, false, false),
                new Money(amortCashOp, "BOND_PRINCIPAL_CREDIT", "CASH", "RUB", bd("999.99"), D0.plusDays(6), true, false, false),
                new Money(redCashOp, "BOND_PRINCIPAL_CREDIT", "CASH", "RUB", bd("2000.01"), D0.plusDays(9), true, false, false));

        var facts = new Facts(new Scope(UUID.randomUUID(), "MANUAL"), instruments, events, money);
        var noFx = new ExchangeRateProvider(mock(MarketDataClient.class), Optional.empty())
                .load(Set.of(), Set.of(), Currency.RUB);

        // DAY+3: after buy, before coupon -> paid ACI kept in costBasis, cleanTradeBasis separate.
        var atBuy = LedgerFinancials.summarize(facts, D0.plusDays(3), Currency.RUB, noFx,
                new LedgerValuation.Value(bd("2954.535"), bd("2954.535"), null), D0);
        assertThat(atBuy.status()).isEqualTo("confirmed");
        assertThat(atBuy.positions()).singleElement().satisfies(p -> {
            assertThat(p.cleanTradeBasis()).isEqualTo("2917.5");
            assertThat(p.paidAccruedInterest()).isEqualTo("37.035");
            assertThat(p.costBasis()).isEqualTo("2955.765");
        });
        assertThat(atBuy.realizedPnl()).isEqualTo("0");
        assertThat(atBuy.unrealizedPnl()).isEqualTo("-1.23");

        // DAY+4: coupon arrived -> paid ACI recovered out of position costBasis; market ACI resets to 0.
        var afterCoupon = LedgerFinancials.summarize(facts, D0.plusDays(4), Currency.RUB, noFx,
                new LedgerValuation.Value(bd("2917.5"), bd("2917.5"), null), D0);
        assertThat(afterCoupon.positions()).singleElement().satisfies(p -> {
            assertThat(p.cleanTradeBasis()).isEqualTo("2917.5");
            assertThat(p.paidAccruedInterest()).isEqualTo("0");
            assertThat(p.costBasis()).isEqualTo("2918.73");
        });
        assertThat(afterCoupon.realizedPnl()).isEqualTo("0");
        assertThat(afterCoupon.unrealizedPnl()).isEqualTo("-1.23");

        // DAY+5: amortization effective, principal cash arrives on DAY+6 -> partial until DAY+6.
        var pendingAmort = LedgerFinancials.summarize(facts, D0.plusDays(5), Currency.RUB, noFx,
                LedgerValuation.Value.gap("missing_close"), D0);
        assertThat(pendingAmort.status()).isEqualTo("partial");
        assertThat(pendingAmort.reasons()).contains("bond_principal_credit_pending");
        assertThat(pendingAmort.realizedPnl()).isNull();
        assertThat(pendingAmort.positions()).singleElement().satisfies(p -> {
            assertThat(p.nominal()).isEqualTo("666.67");
            assertThat(p.cleanTradeBasis()).isEqualTo("1945.009725");
        });

        // DAY+6: principal cash 999.99 received -> realized principal return net of proportional buy fee.
        var afterAmort = LedgerFinancials.summarize(facts, D0.plusDays(6), Currency.RUB, noFx,
                LedgerValuation.Value.gap("missing_close"), D0);
        assertThat(afterAmort.reasons()).containsExactly("payout_breakdown_unconfirmed");
        assertThat(afterAmort.realizedPnl()).isEqualTo("27.0897291");
        assertThat(afterAmort.realizedPriceEffect()).isEqualTo("27.0897291");
        assertThat(afterAmort.realizedFxEffect()).isEqualTo("0");

        // DAY+9: full redemption settled -> closed cleanly with full principal P&L minus fee.
        var afterRedemption = LedgerFinancials.summarize(facts, D0.plusDays(9), Currency.RUB, noFx,
                new LedgerValuation.Value(bd("4144.225"), BigDecimal.ZERO, null), D0);
        assertThat(afterRedemption.reasons()).containsExactly("payout_breakdown_unconfirmed");
        assertThat(afterRedemption.positions()).isEmpty();
        assertThat(afterRedemption.costBasis()).isEqualTo("0");
        assertThat(afterRedemption.realizedPnl()).isEqualTo("81.27");
        assertThat(afterRedemption.priceEffect()).isEqualTo("81.27");
        assertThat(afterRedemption.fxEffect()).isEqualTo("0");
    }

    @Test
    void bondSaleBeforeCouponReleasesProportionalCleanBasisAndPaidAci() {
        UUID buyOp = UUID.randomUUID();
        UUID sellOp = UUID.randomUUID();
        var instruments = List.of(new Instrument(1L, "OFZ-SALE", "RU000A101SALE", "RUB"));
        var events = List.of(
                new Event(buyOp, 1L, "BUY", D0, bd("3"), null, bd("1000"), "RUB", null, null, false, D0, D0),
                new Event(sellOp, 1L, "SELL", D0.plusDays(2), bd("-1"), null, bd("1000"), "RUB", null, null, false, D0.plusDays(2), D0.plusDays(2)));
        var money = List.of(
                new Money(buyOp, "BOND_EVENT", "CASH", "RUB", bd("-2954.535"), D0, true, false, false),
                new Money(buyOp, "BOND_EVENT", "ACCRUED_INTEREST", "RUB", bd("-37.035"), D0, false, false, false),
                new Money(buyOp, "BOND_EVENT", "FEE", "RUB", bd("-1.23"), D0, true, false, false),
                new Money(sellOp, "BOND_EVENT", "CASH", "RUB", bd("1011"), D0.plusDays(2), true, false, false),
                new Money(sellOp, "BOND_EVENT", "ACCRUED_INTEREST", "RUB", bd("15"), D0.plusDays(2), true, false, false),
                new Money(sellOp, "BOND_EVENT", "FEE", "RUB", bd("-0.37"), D0.plusDays(2), true, false, false));
        var facts = new Facts(new Scope(UUID.randomUUID(), "MANUAL"), instruments, events, money);
        var noFx = new ExchangeRateProvider(mock(MarketDataClient.class), Optional.empty())
                .load(Set.of(), Set.of(), Currency.RUB);

        var result = LedgerFinancials.summarize(facts, D0.plusDays(2), Currency.RUB, noFx,
                LedgerValuation.Value.gap("missing_close"), D0);
        assertThat(result.status()).isEqualTo("confirmed");
        assertThat(result.positions()).singleElement().satisfies(p -> {
            assertThat(p.cleanTradeBasis()).isEqualTo("1945");
            assertThat(p.paidAccruedInterest()).isEqualTo("24.69");
            assertThat(p.costBasis()).isEqualTo("1970.51");
        });
        // proceeds = 1011 + 15 - 0.37 = 1025.63; released = 972.5 + 12.345 + 0.41 = 985.255 -> 40.375
        assertThat(result.realizedPnl()).isEqualTo("40.375");
    }

    @Test
    void multiCurrencyResultDecomposesPriceAndFxEffectWithoutRewritingHistoricalCostBasis() {
        UUID depOp = UUID.randomUUID();
        UUID buyOp = UUID.randomUUID();
        UUID sellOp = UUID.randomUUID();
        var instruments = List.of(new Instrument(2L, "AAPL", "US0378331005", "USD"));
        var events = List.of(
                new Event(buyOp, 2L, "BUY", D0, bd("2"), null, null, null, null, null, false, D0, D0),
                new Event(sellOp, 2L, "SELL", D0.plusDays(1), bd("-1"), null, null, null, null, null, false, D0.plusDays(1), D0.plusDays(1)));
        var money = List.of(
                new Money(depOp, "DEPOSIT", "CASH", "USD", bd("20"), D0, true, false, false),
                new Money(buyOp, "BUY", "CASH", "USD", bd("-20"), D0, true, false, false),
                new Money(sellOp, "SELL", "CASH", "USD", bd("12"), D0.plusDays(1), true, false, false));

        var market = mock(MarketDataClient.class);
        when(market.isConfigured()).thenReturn(true);
        when(market.exchangeRates(anySet(), anySet())).thenReturn(List.of(
                new FxRate(Currency.USD, D0, D0, "cbr", BigDecimal.ONE, bd("80"), "CBR_XML_DAILY_DATE_REQ"),
                new FxRate(Currency.USD, D0.plusDays(1), D0.plusDays(1), "cbr", BigDecimal.ONE, bd("100"), "CBR_XML_DAILY_DATE_REQ"),
                new FxRate(Currency.USD, D0.plusDays(2), D0.plusDays(2), "cbr", BigDecimal.ONE, bd("90"), "CBR_XML_DAILY_DATE_REQ")));
        var fx = new ExchangeRateProvider(market, Optional.empty())
                .load(Set.of(D0, D0.plusDays(1), D0.plusDays(2)), Set.of(Currency.USD), Currency.RUB);

        // Valuation of remaining 1 USD share @ 15 USD on D2 (FX=90) => 1350 RUB; cash = 12 USD @ 100 hist = 1200, @ 90 now = 1080 (-120 cashFx).
        var result = LedgerFinancials.summarize(
                new Facts(new Scope(UUID.randomUUID(), "MANUAL"), instruments, events, money),
                D0.plusDays(2), Currency.RUB, fx,
                new LedgerValuation.Value(bd("2430"), bd("1350"), null), D0);

        assertThat(result.costBasis()).isEqualTo("800");
        assertThat(result.realizedPnl()).isEqualTo("400");
        assertThat(result.realizedPriceEffect()).isEqualTo("200");
        assertThat(result.realizedFxEffect()).isEqualTo("200");
        assertThat(result.unrealizedPnl()).isEqualTo("550");
        assertThat(result.unrealizedPriceEffect()).isEqualTo("450");
        assertThat(result.unrealizedFxEffect()).isEqualTo("100");
        assertThat(result.priceEffect()).isEqualTo("650");
        assertThat(result.fxEffect()).isEqualTo("300");
        assertThat(result.cashFxEffect()).isEqualTo("-120");
    }

    private static BigDecimal bd(String value) { return new BigDecimal(value); }
}
