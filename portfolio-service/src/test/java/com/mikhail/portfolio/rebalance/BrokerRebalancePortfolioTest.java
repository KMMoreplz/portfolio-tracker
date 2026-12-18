package com.mikhail.portfolio.rebalance;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.domain.AssetClass;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BrokerRebalancePortfolioTest {
    private final long owner = 17;
    private final UUID account = UUID.randomUUID();
    private final BrokerConnections connections = mock(BrokerConnections.class);
    private final MarketDataClient market = mock(MarketDataClient.class);
    private final BrokerRebalancePortfolio reader = new BrokerRebalancePortfolio(connections, market);

    @Test
    void matchingEtfListingDoesNotProveFundComposition() {
        assertFundStaysUnclassified(new InstrumentIdentity("fund-uid", "fund-uid", null, "RU000A000001", "TQTF", "etf"));
    }

    @Test
    void evenMatchingIdentityWithConflictingKindDoesNotProveFundComposition() {
        assertFundStaysUnclassified(new InstrumentIdentity("fund-uid", "fund-uid", null, "RU000A000001", "TQTF", "share"));
    }

    @Test
    void sameTickerWithDifferentIdentityCannotClassifyFund() {
        assertFundStaysUnclassified(new InstrumentIdentity("different-uid", "different-uid", "BBG000000001", "RU000A000001", "TQTF", "share"));
    }

    @Test
    void sameTickerDoesNotAttachAnotherEtfListing() {
        assertFundStaysUnclassified(new InstrumentIdentity("different-uid", "different-uid", "BBG000000001", "RU000A000001", "TQTF", "etf"));
    }

    @Test
    void unknownFundValueKeepsCashAndDoesNotInventIndividualValuation() {
        when(connections.currentPortfolio(owner, account)).thenReturn(snapshot(null, "25000.50", true));
        var result = reader.read(owner, account);
        // Фонд больше не блокирует расчёт, но неполный снимок без агрегатов классов остаётся честным пробелом.
        assertEquals("broker_valuation_unavailable", result.breakdown().gapReason());
        assertEquals(AssetClass.UNKNOWN, result.breakdown().holdings().getFirst().assetClass());
        assertNull(result.breakdown().holdings().getFirst().valueRub());
        assertEquals(new java.math.BigDecimal("25000.50"), result.breakdown().freeCashRub());
    }

    @Test
    void noShareRowsAndNoShareAggregateMeansZeroInACompleteBondSnapshot() {
        when(connections.currentPortfolio(owner, account)).thenReturn(new BrokerPortfolio(
                "2026-12-16T12:00:00Z", List.of(
                        new BrokerPortfolio.Position("bond-one", "OFZ1", "bond", "3", "987.12", "12.34", "2998.38"),
                        new BrokerPortfolio.Position("bond-two", "OFZ2", "bond", "8", "990", "5.12", "7960.96")),
                null, null, null, null, "10000", "2026-12-16T12:00:01Z", false));
        var result = reader.read(owner, account);
        assertNull(result.breakdown().gapReason());
        assertEquals(java.math.BigDecimal.ZERO, result.totals().equity());
        assertEquals(new java.math.BigDecimal("10959.34"), result.totals().bond());
        assertEquals(result.totals().bond(), result.totals().securities());
    }

    @Test
    void confirmedClassDoesNotDistributeAnAggregateToABondWithMissingInterest() {
        when(connections.currentPortfolio(owner, account)).thenReturn(new BrokerPortfolio(
                "2026-12-16T12:00:00Z", List.of(new BrokerPortfolio.Position("bond-one", "OFZ1", "bond", "20",
                        "1000", null, null)), null, "20000", null, null, "10000", null, true, false));
        var result = reader.read(owner, account);
        assertNull(result.breakdown().gapReason());
        assertEquals(new java.math.BigDecimal("20000"), result.totals().securities());
        assertNull(result.breakdown().holdings().getFirst().valueRub());
    }

    private void assertFundStaysUnclassified(InstrumentIdentity identity) {
        when(market.instrumentInfo("TMOS", null)).thenReturn(Optional.of(new InstrumentInfo(
                "TMOS", "Fund", identity.isin(), "RUB", 1, "fixture", identity)));
        when(connections.currentPortfolio(owner, account)).thenReturn(snapshot("5000.25", "25000.50", false));
        var result = reader.read(owner, account);
        // Листинг описывает инструмент, но не состав фонда: класс остаётся неизвестным и в доли не попадает.
        assertNull(result.breakdown().gapReason());
        var holding = result.breakdown().holdings().getFirst();
        assertEquals(AssetClass.UNKNOWN, holding.assetClass());
        assertNull(holding.issueReason());
        assertEquals("fund-uid", holding.sourceInstrumentId());
        assertTrue(identity.isValid(), "Test listing must satisfy the market-data contract");
        if ("etf".equals(identity.kind()) && "fund-uid".equals(identity.instrumentUid())) {
            assertEquals(identity.isin(), holding.isin());
        } else {
            assertNull(holding.isin());
        }
        assertEquals(new java.math.BigDecimal("5000.25"), holding.valueRub());
        assertEquals(new java.math.BigDecimal("5000.25"), result.totals().funds());
        assertEquals(java.math.BigDecimal.ZERO, result.totals().equity());
        assertEquals(java.math.BigDecimal.ZERO, result.totals().bond());
    }

    private static BrokerPortfolio snapshot(String value, String cash, boolean partial) {
        return new BrokerPortfolio("2026-12-16T12:00:00Z",
                List.of(new BrokerPortfolio.Position("fund-uid", "TMOS", "etf", "5", "1000", null, value)),
                null, null, value, null, cash, "2026-12-16T12:00:01Z", partial);
    }
}
