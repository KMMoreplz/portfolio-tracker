package com.mikhail.portfolio.rebalance;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.domain.AssetClass;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.portfolio.analytics.LedgerValuation;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Converts the authorized current broker snapshot without manufacturing ledger operations or local instrument IDs. */
@Component
public class BrokerRebalancePortfolio {
    private final BrokerConnections connections;
    private final MarketDataClient market;

    public BrokerRebalancePortfolio(@Autowired(required = false) BrokerConnections connections, MarketDataClient market) {
        this.connections = connections;
        this.market = market;
    }

    public Result read(long ownerId, UUID accountId) {
        if (connections == null) throw new IllegalStateException("Broker connection is unavailable");
        var snapshot = connections.currentPortfolio(ownerId, accountId);
        if (snapshot == null) throw new IllegalStateException("Broker connection is unavailable");
        var holdings = new ArrayList<LedgerValuation.HoldingBreakdown>();
        boolean unsupported = false;
        for (var position : snapshot.positions()) {
            String type = position.instrumentType();
            if ("currency".equals(type)) continue;
            var assetClass = "share".equals(type) ? AssetClass.EQUITY : "bond".equals(type) ? AssetClass.BOND : AssetClass.UNKNOWN;
            // Фонд распознаётся только типом инструмента брокера, никогда названием или тикером.
            boolean fund = "etf".equals(type);
            boolean unsupportedRow = assetClass == AssetClass.UNKNOWN && !fund;
            unsupported |= unsupportedRow;
            var info = fund ? matchingFundListing(position) : null;
            holdings.add(new LedgerValuation.HoldingBreakdown(null,
                    position.ticker() == null ? position.instrumentId() : position.ticker(),
                    info == null ? null : info.isin(), position.unitPriceRub() != null ? "RUB" : info == null ? null : info.currency(),
                    decimal(position.quantity()), null, null, assetClass, decimal(position.valueRub()), null,
                    unsupportedRow ? "unknown_asset_class" : null, position.instrumentId(),
                    position.instrumentName() != null ? position.instrumentName() : info == null ? null : info.name()));
        }
        var equity = classTotal(snapshot, "share", snapshot.sharesRub());
        var bond = classTotal(snapshot, "bond", snapshot.bondsRub());
        var funds = classTotal(snapshot, "etf", snapshot.fundsRub());
        var cash = decimal(snapshot.cashRub());
        // Фонды исключены только из базы долей и рекомендаций; их сумма и строка сохраняются.
        var securities = !snapshot.hasAllocationGap() && !unsupported && equity != null && bond != null && funds != null
                ? equity.add(bond).add(funds) : null;
        var totals = new Totals(equity, bond, funds, securities,
                snapshot.partial() ? null : decimal(snapshot.totalRub()));
        String gap = unsupported ? "unknown_asset_class"
                : snapshot.currencyUnconfirmed() ? "broker_currency_unconfirmed"
                : equity == null || bond == null ? "broker_valuation_unavailable"
                : snapshot.hasAllocationGap() ? "broker_snapshot_incomplete" : null;
        return new Result(new LedgerValuation.DayBreakdown(gap, cash,
                cash == null ? Map.of() : Map.of("RUB", cash), List.copyOf(holdings), false),
                totals, snapshot.receivedAt());
    }

    private static BigDecimal classTotal(BrokerPortfolio snapshot, String type, String amount) {
        // A class total is already the whole class (including any broker-valued interest). It is not a row price.
        BigDecimal aggregate = decimal(amount);
        if (aggregate != null) return aggregate;
        var rows = snapshot.positions().stream().filter(p -> type.equals(p.instrumentType())).toList();
        if (rows.isEmpty() && snapshot.hasAllocationGap()) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (var row : rows) {
            var value = decimal(row.valueRub());
            if (value == null) return null;
            sum = sum.add(value);
        }
        return sum;
    }

    private InstrumentInfo matchingFundListing(BrokerPortfolio.Position position) {
        if (position.ticker() == null || position.instrumentId() == null) return null;
        try {
            var info = market.instrumentInfo(position.ticker(), null).orElse(null);
            var identity = info == null ? null : info.identity();
            // These sources describe the listing, not the underlying assets. Only attach matching descriptive data.
            if (identity != null && identity.isValid() && "etf".equals(identity.kind())
                    && position.ticker().equals(info.ticker())
                    && (position.instrumentId().equals(identity.instrumentUid()) || position.instrumentId().equals(identity.figi()))) {
                return info;
            }
        } catch (MarketDataUnavailableException unavailable) {
            // A missing listing does not invalidate confirmed amounts from the broker.
        }
        return null;
    }

    private static BigDecimal decimal(String value) {
        if (value == null) return null;
        try { return new BigDecimal(value); }
        catch (NumberFormatException invalid) { return null; }
    }

    record Totals(BigDecimal equity, BigDecimal bond, BigDecimal funds, BigDecimal securities, BigDecimal account) {}
    public record Result(LedgerValuation.DayBreakdown breakdown, Totals totals, String receivedAt) {}
}
