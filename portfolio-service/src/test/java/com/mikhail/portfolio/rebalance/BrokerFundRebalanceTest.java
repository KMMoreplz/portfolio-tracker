package com.mikhail.portfolio.rebalance;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.domain.AssetClass;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Правило 60/40 на брокерском счёте с фондами: фонды и деньги исключены только из базы долей
 * и рекомендаций, но остаются в составе, суммах и итоге счёта.
 */
class BrokerFundRebalanceTest {

    private static final long OWNER = 17;
    private static final UUID ACCOUNT = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 18);

    private final BrokerConnections connections = mock(BrokerConnections.class);
    private final MarketDataClient market = mock(MarketDataClient.class);
    private final BrokerRebalancePortfolio reader = new BrokerRebalancePortfolio(connections, market);

    private static BrokerPortfolio.Position position(String id, String ticker, String type, String quantity,
                                                     String price, String value, String name) {
        return new BrokerPortfolio.Position(id, ticker, type, quantity, price, null, value, name);
    }

    private static RebalanceTargetView target(int equity, int bond) {
        return new RebalanceTargetView(ACCOUNT, true, equity, bond,
                new BigDecimal("5.00"), new BigDecimal("1000.00"), null);
    }

    /** Контрольный счёт: акции 30 000, облигации 10 000, фонд 20 000, деньги 5 000, официальный итог 65 000. */
    private BrokerRebalancePortfolio.Result controlSnapshot() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "10", "3000", "30000", "Сбер"),
                        position("bond-1", "OFZ1", "bond", "10", "1000", "10000", "ОФЗ 1"),
                        position("fund-1", "TMOS", "etf", "5", "4000", "20000", "Фонд TMOS")),
                "30000", "10000", "20000", "65000", "5000", "2026-12-18T12:00:01Z", false));
        return reader.read(OWNER, ACCOUNT);
    }

    @Test
    void recognizedFundDoesNotBlockAndStaysOutsideShareBase() {
        var result = controlSnapshot();

        assertThat(result.breakdown().gapReason()).isNull();
        assertThat(result.totals().equity()).isEqualByComparingTo("30000");
        assertThat(result.totals().bond()).isEqualByComparingTo("10000");
        assertThat(result.totals().funds()).isEqualByComparingTo("20000");
        // Сумма всех бумаг не меняет смысл: акции + облигации + фонды.
        assertThat(result.totals().securities()).isEqualByComparingTo("60000");
        assertThat(result.breakdown().freeCashRub()).isEqualByComparingTo("5000");

        var fund = result.breakdown().holdings().stream().filter(h -> "TMOS".equals(h.ticker())).findFirst().orElseThrow();
        assertThat(fund.assetClass()).isEqualTo(AssetClass.UNKNOWN);
        assertThat(fund.valueRub()).isEqualByComparingTo("20000");
        assertThat(fund.instrumentName()).isEqualTo("Фонд TMOS");
    }

    @Test
    void controlSharesAre75And25OfEquityPlusBonds() {
        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), controlSnapshot());

        assertThat(evaluation.status()).isNotEqualTo("blocked");
        assertThat(evaluation.reason()).isNull();
        assertThat(evaluation.shareBaseRub()).isEqualByComparingTo("40000.00");
        assertThat(evaluation.securitiesValueRub()).isEqualByComparingTo("60000.00");
        assertThat(evaluation.fundsValueRub()).isEqualByComparingTo("20000.00");
        assertThat(evaluation.totalAccountValueRub()).isEqualByComparingTo("65000.00");
        assertThat(evaluation.freeCashRub()).isEqualByComparingTo("5000.00");
        assertThat(evaluation.classes()).extracting(c -> c.currentSharePercent().toPlainString())
                .containsExactly("75.00", "25.00");
        // Фонды не увеличивают доступный бюджет: доступны только свободные 5 000.
        assertThat(evaluation.effectiveBudgetRub()).isEqualByComparingTo("5000.00");
    }

    @Test
    void explicitContributionGoesToBondsAndWarnsAboutMissingFreeCash() {
        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                new BigDecimal("10000"), target(60, 40), controlSnapshot());

        assertThat(evaluation.status()).isEqualTo("action_required");
        assertThat(evaluation.recommendations()).extracting(r -> r.assetClass() + ":" + r.action() + ":" + r.amountRub())
                .containsExactly("EQUITY:HOLD:0.00", "BOND:BUY:10000.00");
        assertThat(evaluation.warnings()).anyMatch(w -> w.contains("превышает текущий свободный остаток"));
    }

    @Test
    void transferWithoutContributionMovesSixThousandFromSharesToBonds() {
        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.TRANSFER,
                null, target(60, 40), controlSnapshot());

        assertThat(evaluation.status()).isEqualTo("action_required");
        assertThat(evaluation.effectiveBudgetRub()).isEqualByComparingTo("0.00");
        assertThat(evaluation.recommendations()).extracting(r -> r.assetClass() + ":" + r.action() + ":" + r.amountRub())
                .containsExactly("EQUITY:SELL:6000.00", "BOND:BUY:6000.00");
    }

    @Test
    void balancedSharesProduceNoAction() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "8", "3000", "24000", "Сбер"),
                        position("bond-1", "OFZ1", "bond", "16", "1000", "16000", "ОФЗ 1"),
                        position("fund-1", "TMOS", "etf", "5", "4000", "20000", "Фонд TMOS")),
                "24000", "16000", "20000", "65000", "5000", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("within_threshold");
        assertThat(evaluation.actionNeeded()).isFalse();
    }

    @Test
    void bondsOnlyAccountStillComputesShares() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("bond-1", "OFZ1", "bond", "40", "1000", "40000", "ОФЗ 1")),
                null, "40000", null, "45000", "5000", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isNotEqualTo("blocked");
        assertThat(evaluation.shareBaseRub()).isEqualByComparingTo("40000.00");
        assertThat(evaluation.equityValueRub()).isEqualByComparingTo("0.00");
    }

    @Test
    void fundWithoutNameAndPriceDoesNotInventTotals() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "10", "3000", "30000", "Сбер"),
                        position("bond-1", "OFZ1", "bond", "10", "1000", "10000", "ОФЗ 1"),
                        position("fund-1", null, "etf", "5", null, null, null)),
                "30000", "10000", null, null, "5000", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isNotEqualTo("blocked");
        assertThat(evaluation.shareBaseRub()).isEqualByComparingTo("40000.00");
        assertThat(evaluation.fundsValueRub()).isNull();
        assertThat(evaluation.securitiesValueRub()).isNull();
        assertThat(evaluation.totalAccountValueRub()).isNull();
    }

    @Test
    void fundOnlyAccountReportsMissingSharesInsteadOfEmptyPortfolio() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("fund-1", "TMOS", "etf", "5", "4000", "20000", "Фонд TMOS")),
                null, null, "20000", "25000", "5000", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("blocked");
        assertThat(evaluation.reason()).isEqualTo("no_equity_or_bond");
        assertThat(evaluation.reason()).isNotEqualTo("empty_portfolio");
        assertThat(evaluation.warnings()).anyMatch(w -> w.contains("Нет акций и облигаций для распределения"));
        assertThat(evaluation.classes()).isEmpty();
        assertThat(evaluation.fundsValueRub()).isEqualByComparingTo("20000.00");
    }

    @Test
    void fundOnlyAccountWithoutCashReportsTheSameReason() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("fund-1", "TMOS", "etf", "5", "4000", "20000", "Фонд TMOS")),
                null, null, "20000", "20000", "0", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.TRANSFER,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("blocked");
        assertThat(evaluation.reason()).isEqualTo("no_equity_or_bond");
    }

    @Test
    void unsupportedInstrumentTypeStillBlocks() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "10", "3000", "30000", "Сбер"),
                        position("fut-1", "FUT", "futures", "1", "1000", "1000", "Фьючерс")),
                "30000", null, null, "31000", "0", "2026-12-18T12:00:01Z", false));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("blocked");
        assertThat(evaluation.reason()).isEqualTo("unknown_asset_class");
        assertThat(evaluation.classes()).isEmpty();
    }

    @Test
    void unconfirmedCurrencyStillBlocks() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "10", "3000", "30000", "Сбер"),
                        position("bond-1", "OFZ1", "bond", "10", "1000", "10000", "ОФЗ 1")),
                "30000", "10000", null, "45000", "5000", "2026-12-18T12:00:01Z", false, false, true));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("blocked");
        assertThat(evaluation.reason()).isEqualTo("broker_currency_unconfirmed");
    }

    @Test
    void includedClassWithoutAggregateStillBlocks() {
        when(connections.currentPortfolio(OWNER, ACCOUNT)).thenReturn(new BrokerPortfolio(
                "2026-12-18T12:00:00Z",
                List.of(position("share-1", "SBER", "share", "10", "3000", "30000", "Сбер"),
                        position("bond-1", "OFZ1", "bond", "10", "1000", null, "ОФЗ 1")),
                "30000", null, null, null, "5000", "2026-12-18T12:00:01Z", true, true));

        var evaluation = RebalanceRuleEngine.evaluateBroker(ACCOUNT, "BROKER", DAY, RebalanceMode.CONTRIBUTION,
                null, target(60, 40), reader.read(OWNER, ACCOUNT));

        assertThat(evaluation.status()).isEqualTo("blocked");
        assertThat(evaluation.reason()).isEqualTo("broker_valuation_unavailable");
    }
}
