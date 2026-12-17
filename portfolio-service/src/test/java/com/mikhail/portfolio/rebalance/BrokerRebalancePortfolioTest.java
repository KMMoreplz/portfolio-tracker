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
        assertUnclassified(new InstrumentIdentity("fund-uid", "fund-uid", null, "RU000A000001", "TQTF", "etf"));
    }

    @Test
    void evenMatchingIdentityWithConflictingKindDoesNotProveFundComposition() {
        assertUnclassified(new InstrumentIdentity("fund-uid", "fund-uid", null, "RU000A000001", "TQTF", "share"));
    }

    @Test
    void sameTickerWithDifferentIdentityCannotClassifyFund() {
        assertUnclassified(new InstrumentIdentity("different-uid", "different-uid", "BBG000000001", "RU000A000001", "TQTF", "share"));
    }

    @Test
    void sameTickerDoesNotAttachAnotherEtfListing() {
        assertUnclassified(new InstrumentIdentity("different-uid", "different-uid", "BBG000000001", "RU000A000001", "TQTF", "etf"));
    }

    @Test
    void unknownFundKeepsCashAndDoesNotInventIndividualValuation() {
        when(connections.currentPortfolio(owner, account)).thenReturn(snapshot(null, "25000.50", true));
        var result = reader.read(owner, account);
        assertEquals("unknown_asset_class", result.breakdown().gapReason());
        assertEquals(AssetClass.UNKNOWN, result.breakdown().holdings().getFirst().assetClass());
        assertNull(result.breakdown().holdings().getFirst().valueRub());
        assertEquals(new java.math.BigDecimal("25000.50"), result.breakdown().freeCashRub());
    }

    private void assertUnclassified(InstrumentIdentity identity) {
        when(market.instrumentInfo("TMOS", null)).thenReturn(Optional.of(new InstrumentInfo(
                "TMOS", "Fund", identity.isin(), "RUB", 1, "fixture", identity)));
        when(connections.currentPortfolio(owner, account)).thenReturn(snapshot("5000.25", "25000.50", false));
        var result = reader.read(owner, account);
        assertEquals("unknown_asset_class", result.breakdown().gapReason());
        var holding = result.breakdown().holdings().getFirst();
        assertEquals(AssetClass.UNKNOWN, holding.assetClass());
        assertEquals("fund-uid", holding.sourceInstrumentId());
        assertTrue(identity.isValid(), "Test listing must satisfy the market-data contract");
        if ("etf".equals(identity.kind()) && "fund-uid".equals(identity.instrumentUid())) {
            assertEquals(identity.isin(), holding.isin());
        } else {
            assertNull(holding.isin());
        }
        assertEquals(new java.math.BigDecimal("5000.25"), holding.valueRub());
    }

    private static BrokerPortfolio snapshot(String value, String cash, boolean partial) {
        return new BrokerPortfolio("2026-12-16T12:00:00Z",
                List.of(new BrokerPortfolio.Position("fund-uid", "TMOS", "etf", "5", "1000", null, value)),
                null, null, value, null, cash, "2026-12-16T12:00:01Z", partial);
    }
}
