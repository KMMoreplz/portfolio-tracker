package com.mikhail.portfolio.rebalance;

import com.mikhail.common.domain.AssetClass;
import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import com.mikhail.portfolio.analytics.LedgerValuation;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class RebalanceServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 2, 10);
    private static final UUID ACCOUNT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Test
    void contributionMode_distributesFreeCashTowardTarget_andExcludesCashFromShareDenominator() {
        // E = 70_000 RUB (70%), B = 30_000 RUB (30%), S = 100_000 RUB, Cash = 20_000 RUB.
        // Note: cash MUST NOT enter the 70/30 share denominator.
        // Target 60/40, threshold 5 p.p. -> current deviation 10 p.p. > 5 p.p.
        // T = 100_000 + 20_000 = 120_000 -> E* = 72_000 (+2_000), B* = 48_000 (+18_000).
        var target = target(60, 40, "5.00", "1000.00");
        var breakdown = new LedgerValuation.DayBreakdown(
                null,
                new BigDecimal("20000"),
                Map.of("RUB", new BigDecimal("20000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "70000"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "30", "1000", "RUB", AssetClass.BOND, "30000")
                ),
                false);

        var result = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null,
                target, breakdown, null);

        assertThat(result.status()).isEqualTo("action_required");
        assertThat(result.actionNeeded()).isTrue();
        assertThat(result.withinThreshold()).isFalse();
        assertThat(result.partialAlignment()).isFalse();
        assertThat(result.budgetFromFreeCash()).isTrue();
        assertThat(result.effectiveBudgetRub()).isEqualByComparingTo("20000.00");
        assertThat(result.securitiesValueRub()).isEqualByComparingTo("100000.00");
        assertThat(result.freeCashRub()).isEqualByComparingTo("20000.00");
        assertThat(result.totalAccountValueRub()).isEqualByComparingTo("120000.00");

        var equity = classOf(result, AssetClass.EQUITY);
        var bond = classOf(result, AssetClass.BOND);
        assertThat(equity.currentSharePercent()).isEqualByComparingTo("70.00");
        assertThat(equity.deviationPp()).isEqualByComparingTo("10.00");
        assertThat(bond.currentSharePercent()).isEqualByComparingTo("30.00");
        assertThat(bond.deviationPp()).isEqualByComparingTo("-10.00");

        var recE = recOf(result, AssetClass.EQUITY);
        var recB = recOf(result, AssetClass.BOND);
        assertThat(recE.action()).isEqualTo("BUY");
        assertThat(recE.amountRub()).isEqualByComparingTo("2000.00");
        assertThat(recB.action()).isEqualTo("BUY");
        assertThat(recB.amountRub()).isEqualByComparingTo("18000.00");
        assertThat(equity.projectedSharePercent()).isEqualByComparingTo("60.00");
        assertThat(bond.projectedSharePercent()).isEqualByComparingTo("40.00");
    }

    @Test
    void contributionMode_marksPartialAlignmentWhenOverweightExceedsBudgetWithoutSelling() {
        // E = 80_000 (80%), B = 20_000 (20%), S = 100_000, budget = 10_000 -> T = 110_000, E* = 66_000 < E.
        // Without selling, all 10_000 goes to bonds -> E = 72.73%, B = 27.27% (partial_alignment).
        // Exact 60/40 requires total S_needed = 80_000 / 0.60 = 133_333.33, extra = 23_333.33.
        var target = target(60, 40, "5.00", "1000.00");
        var breakdown = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("10000"), Map.of("RUB", new BigDecimal("10000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "80000"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "20", "1000", "RUB", AssetClass.BOND, "20000")
                ), false);

        var result = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, breakdown, null);

        assertThat(result.status()).isEqualTo("partial_alignment");
        assertThat(result.partialAlignment()).isTrue();
        assertThat(result.actionNeeded()).isTrue();
        assertThat(recOf(result, AssetClass.EQUITY).action()).isEqualTo("HOLD");
        assertThat(recOf(result, AssetClass.EQUITY).amountRub()).isEqualByComparingTo("0.00");
        assertThat(recOf(result, AssetClass.BOND).action()).isEqualTo("BUY");
        assertThat(recOf(result, AssetClass.BOND).amountRub()).isEqualByComparingTo("10000.00");
        assertThat(result.requiredExtraBudgetRub()).isEqualByComparingTo("23333.33");
        assertThat(result.warnings()).anyMatch(w -> w.contains("без продаж"));
    }

    @Test
    void transferMode_computesSellAndBuyAndIncludesCostWarnings() {
        var target = target(60, 40, "5.00", "1000.00");
        var breakdown = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("5000"), Map.of("RUB", new BigDecimal("5000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "80000"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "20", "1000", "RUB", AssetClass.BOND, "20000")
                ), false);

        var result = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.TRANSFER, BigDecimal.ZERO, target, breakdown, null);

        assertThat(result.status()).isEqualTo("action_required");
        assertThat(result.actionNeeded()).isTrue();
        assertThat(result.budgetFromFreeCash()).isFalse();
        assertThat(recOf(result, AssetClass.EQUITY).action()).isEqualTo("SELL");
        assertThat(recOf(result, AssetClass.EQUITY).amountRub()).isEqualByComparingTo("20000.00");
        assertThat(recOf(result, AssetClass.BOND).action()).isEqualTo("BUY");
        assertThat(recOf(result, AssetClass.BOND).amountRub()).isEqualByComparingTo("20000.00");
        assertThat(classOf(result, AssetClass.EQUITY).projectedSharePercent()).isEqualByComparingTo("60.00");
        assertThat(classOf(result, AssetClass.BOND).projectedSharePercent()).isEqualByComparingTo("40.00");
        assertThat(result.warnings()).anyMatch(w -> w.toLowerCase().contains("комисси") && w.toLowerCase().contains("налог"));
    }

    @Test
    void thresholdComparison_usesExactValueBeforeRoundingIncludingZeroPp() {
        // 60_005 / 100_000 = 60.005% -> exact deviation 0.005 p.p. > 0.00 p.p.
        var zeroThreshold = target(60, 40, "0.00", "0.00");
        var slightlyOff = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("50000"), Map.of("RUB", new BigDecimal("50000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "60005"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "40", "1000", "RUB", AssetClass.BOND, "39995")
                ), false);

        var offResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.TRANSFER, BigDecimal.ZERO, zeroThreshold, slightlyOff, null);
        assertThat(offResult.withinThreshold()).isFalse();
        assertThat(offResult.status()).isEqualTo("action_required");

        // Exact 60_000 / 40_000 -> deviation 0 <= 0.00 p.p.
        var exact = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("50000"), Map.of("RUB", new BigDecimal("50000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "60000"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "40", "1000", "RUB", AssetClass.BOND, "40000")
                ), false);
        var exactResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.TRANSFER, BigDecimal.ZERO, zeroThreshold, exact, null);
        assertThat(exactResult.withinThreshold()).isTrue();
        assertThat(exactResult.status()).isEqualTo("within_threshold");
        assertThat(exactResult.actionNeeded()).isFalse();

        // Drift 3 p.p. vs threshold 5 p.p. stays withinThreshold in CONTRIBUTION too.
        var fivePp = target(60, 40, "5.00", "1000.00");
        var mild = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("50000"), Map.of("RUB", new BigDecimal("50000")),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "63000"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "37", "1000", "RUB", AssetClass.BOND, "37000")
                ), false);
        var mildResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, fivePp, mild, null);
        assertThat(mildResult.withinThreshold()).isTrue();
        assertThat(mildResult.status()).isEqualTo("within_threshold");
        assertThat(mildResult.actionNeeded()).isFalse();
    }

    @Test
    void belowMinAmountAndEmptyBudget_suppressOperationsCleanly() {
        // Drift 7 p.p. (> threshold 5 p.p.), but needed trade on 10_000 portfolio is 700 RUB < minAmount 1_000 RUB.
        var target = target(60, 40, "5.00", "1000.00");
        var smallPortfolio = new LedgerValuation.DayBreakdown(
                null, BigDecimal.ZERO, Map.of(),
                List.of(
                        holding(1L, "SBER", "RU0009029540", "RUB", "10", null, null, AssetClass.EQUITY, "6700"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "3", "1000", "RUB", AssetClass.BOND, "3300")
                ), false);

        var tooSmallTransfer = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.TRANSFER, BigDecimal.ZERO, target, smallPortfolio, null);
        assertThat(tooSmallTransfer.status()).isEqualTo("no_action");
        assertThat(tooSmallTransfer.reason()).isEqualTo("below_min_amount");
        assertThat(tooSmallTransfer.actionNeeded()).isFalse();

        var emptyBudgetContribution = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, smallPortfolio, null);
        assertThat(emptyBudgetContribution.status()).isEqualTo("no_action");
        assertThat(emptyBudgetContribution.reason()).isEqualTo("empty_budget");
        assertThat(emptyBudgetContribution.actionNeeded()).isFalse();
    }

    @Test
    void blocksCashOnlyEmptyPortfolioAndUnknownAssetClassOrTargetNotConfigured() {
        var target = target(60, 40, "5.00", "1000.00");

        var cashOnly = new LedgerValuation.DayBreakdown(
                "no_securities", new BigDecimal("75000.50"), Map.of("RUB", new BigDecimal("75000.50")), List.of(), false);
        var cashRes = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, cashOnly, null);
        assertThat(cashRes.status()).isEqualTo("blocked");
        assertThat(cashRes.reason()).isEqualTo("no_securities");
        assertThat(cashRes.freeCashRub()).isEqualByComparingTo("75000.50");
        assertThat(cashRes.recommendations()).isEmpty();
        assertThat(cashRes.classes()).isEmpty();

        var empty = new LedgerValuation.DayBreakdown("empty_portfolio", BigDecimal.ZERO, Map.of(), List.of(), false);
        var emptyRes = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, empty, null);
        assertThat(emptyRes.status()).isEqualTo("blocked");
        assertThat(emptyRes.reason()).isEqualTo("empty_portfolio");

        var etfPortfolio = new LedgerValuation.DayBreakdown(
                "unknown_asset_class", new BigDecimal("10000"), Map.of("RUB", new BigDecimal("10000")),
                List.of(holding(3L, "TMOS", "RU000A101X76", "RUB", "10", null, null, AssetClass.UNKNOWN, "50000")), false);
        var etfRes = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, etfPortfolio, null);
        assertThat(etfRes.status()).isEqualTo("blocked");
        assertThat(etfRes.reason()).isEqualTo("unknown_asset_class");

        var noTargetRes = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null,
                RebalanceTargetView.unconfigured(ACCOUNT_ID),
                new LedgerValuation.DayBreakdown(null, new BigDecimal("10000"), Map.of("RUB", new BigDecimal("10000")),
                        List.of(holding(1L, "SBER", "RU0009029540", "RUB", "100", null, null, AssetClass.EQUITY, "70000")), false),
                null);
        assertThat(noTargetRes.status()).isEqualTo("blocked");
        assertThat(noTargetRes.reason()).isEqualTo("target_not_configured");
    }

    @Test
    void lotEstimator_usesConfirmedLotSizeAndFxAndCapsSellsWithoutFabricatingLotSize() {
        var market = Mockito.mock(MarketDataClient.class);
        when(market.isConfigured()).thenReturn(true);
        when(market.exchangeRates(Set.of(DAY), Set.of(Currency.USD)))
                .thenReturn(List.of(new FxRate(Currency.USD, DAY, DAY, "cbr", BigDecimal.ONE, new BigDecimal("100"), "CBR_XML_DAILY_DATE_REQ")));
        var exchangeRates = new ExchangeRateProvider(market, Optional.empty());

        // Buy recommendation for EQUITY: 10_500 RUB.
        // Foreign USD stock: unit price = $15, FX = 100 RUB/USD => 1_500 RUB, lotSize = 2 => lotCost = 3_000 RUB => 3 lots = 6 shares = 9_000 RUB (unallocated 1_500 RUB).
        var usdInfo = new InstrumentInfo("AAPL", "Apple", "US0378331005", "USD", 2, "t-invest",
                new InstrumentIdentity("uid-aapl", "uid-aapl", null, "US0378331005", "SPBXM", "share"));
        var usdCandle = new MarketDataCandle(DAY, new BigDecimal("15"), new BigDecimal("15"), new BigDecimal("15"),
                new BigDecimal("15"), 100L, "USD", "t-invest", usdInfo.identity(), null, Instant.now(), new BigDecimal("15"));
        when(market.instrumentInfo("AAPL", "US0378331005")).thenReturn(Optional.of(usdInfo));
        when(market.issueHistory("AAPL", "US0378331005", DAY, DAY)).thenReturn(Optional.of(List.of(usdCandle)));

        var target = target(60, 40, "2.00", "500.00");
        // Current: E = 49_500 (55.31%), B = 40_000 (44.69%), deviation = 4.69 p.p. > 2.00 p.p., budget = 10_500 -> BUY EQUITY 10_500.00
        var buyBreakdown = new LedgerValuation.DayBreakdown(
                null, new BigDecimal("10500"), Map.of("RUB", new BigDecimal("10500")),
                List.of(
                        holding(1L, "LKOH", "RU0009024277", "RUB", "10", null, null, AssetClass.EQUITY, "49500"),
                        holding(2L, "OFZ", "RU000A1038V6", "RUB", "40", "1000", "RUB", AssetClass.BOND, "40000")
                ), false);

        var estimator = new RebalanceInstrumentEstimator(market, exchangeRates);
        var buyResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, buyBreakdown,
                actions -> estimator.estimate(DAY, "AAPL", "US0378331005", buyBreakdown.holdings(), actions));

        var est = buyResult.instrumentEstimate();
        assertThat(est).isNotNull();
        assertThat(est.confirmed()).isTrue();
        assertThat(est.action()).isEqualTo("BUY");
        assertThat(est.lotSize()).isEqualTo(2);
        assertThat(est.unitPriceRub()).isEqualByComparingTo("1500.00");
        assertThat(est.lotCostRub()).isEqualByComparingTo("3000.00");
        assertThat(est.lots()).isEqualTo(3L);
        assertThat(est.quantity()).isEqualByComparingTo("6");
        assertThat(est.estimatedAmountRub()).isEqualByComparingTo("9000.00");
        assertThat(est.unallocatedRub()).isEqualByComparingTo("1500.00");
        assertThat(est.cappedByHolding()).isFalse();

        // Unavailable market metadata must NOT fabricate lotSize = 1.
        when(market.instrumentInfo("MISSING", null)).thenThrow(new MarketDataUnavailableException("down"));
        var unavailableResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.CONTRIBUTION, null, target, buyBreakdown,
                actions -> estimator.estimate(DAY, "MISSING", null, buyBreakdown.holdings(), actions));
        assertThat(unavailableResult.instrumentEstimate().confirmed()).isFalse();
        assertThat(unavailableResult.instrumentEstimate().reason()).isEqualTo("market_data_unavailable");
        assertThat(unavailableResult.instrumentEstimate().lots()).isNull();

        // Transfer mode SELL BOND where recommended sell = 40_000 RUB, but held bonds = 25 units (lotSize 10 => max 2 lots = 20 units).
        var bondIdentity = new InstrumentIdentity("OFZ", null, null, "RU000A1038V6", "TQOB", "bond");
        var bondInfo = new InstrumentInfo("OFZ", "OFZ", "RU000A1038V6", "RUB", 10, "moex-iss", bondIdentity);
        var bondCandle = new MarketDataCandle(DAY, null, null, null, null, 100L, "RUB", "moex-iss", bondIdentity,
                new BondPrice(new BigDecimal("98"), new BigDecimal("1000"), new BigDecimal("20"), DAY),
                DAY.atTime(18, 0).atZone(com.mikhail.common.marketdata.MarketCalendar.MOSCOW).toInstant(),
                new BigDecimal("1000"));
        when(market.instrumentInfo("OFZ", "RU000A1038V6")).thenReturn(Optional.of(bondInfo));

        var sellBreakdown = new LedgerValuation.DayBreakdown(
                null, BigDecimal.ZERO, Map.of(),
                List.of(
                        holding(1L, "LKOH", "RU0009024277", "RUB", "10", null, null, AssetClass.EQUITY, "20000"),
                        new LedgerValuation.HoldingBreakdown(2L, "OFZ", "RU000A1038V6", "RUB",
                                new BigDecimal("25"), new BigDecimal("1000"), "RUB", AssetClass.BOND,
                                new BigDecimal("80000"), bondCandle, null)
                ), false);
        var sellResult = RebalanceRuleEngine.evaluate(
                ACCOUNT_ID, "MANUAL", DAY, RebalanceMode.TRANSFER, BigDecimal.ZERO, target, sellBreakdown,
                actions -> estimator.estimate(DAY, "OFZ", "RU000A1038V6", sellBreakdown.holdings(), actions));

        var bondEst = sellResult.instrumentEstimate();
        assertThat(bondEst.confirmed()).isTrue();
        assertThat(bondEst.action()).isEqualTo("SELL");
        assertThat(bondEst.lotSize()).isEqualTo(10);
        // Dirty bond price = 1000 * 98% + 20 = 1000 RUB, lotCost = 10_000 RUB -> ideal 4 lots (40_000), capped by 25 held => 2 lots = 20 units = 20_000 RUB.
        assertThat(bondEst.lots()).isEqualTo(2L);
        assertThat(bondEst.quantity()).isEqualByComparingTo("20");
        assertThat(bondEst.estimatedAmountRub()).isEqualByComparingTo("20000.00");
        assertThat(bondEst.cappedByHolding()).isTrue();
    }

    private static RebalanceTargetView target(int equity, int bond, String thresholdPp, String minAmountRub) {
        return new RebalanceTargetView(ACCOUNT_ID, true, equity, bond,
                new BigDecimal(thresholdPp), new BigDecimal(minAmountRub), Instant.parse("2026-02-01T10:00:00Z"));
    }

    private static LedgerValuation.HoldingBreakdown holding(long id, String ticker, String isin, String currency,
                                                            String qty, String nominal, String nominalCurrency,
                                                            AssetClass assetClass, String valueRub) {
        return new LedgerValuation.HoldingBreakdown(id, ticker, isin, currency, new BigDecimal(qty),
                nominal == null ? null : new BigDecimal(nominal), nominalCurrency,
                assetClass, new BigDecimal(valueRub), null, null);
    }

    private static RebalanceEvaluation.ClassBreakdown classOf(RebalanceEvaluation eval, AssetClass assetClass) {
        return eval.classes().stream().filter(c -> c.assetClass() == assetClass).findFirst().orElseThrow();
    }

    private static RebalanceEvaluation.ClassRecommendation recOf(RebalanceEvaluation eval, AssetClass assetClass) {
        return eval.recommendations().stream().filter(c -> c.assetClass() == assetClass).findFirst().orElseThrow();
    }
}
