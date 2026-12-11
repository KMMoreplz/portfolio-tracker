package com.mikhail.portfolio.rebalance;

import com.mikhail.common.domain.AssetClass;
import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.portfolio.analytics.LedgerFinancials;
import com.mikhail.portfolio.analytics.LedgerValuation;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Опциональный расчёт примерного количества лотов и штук для выбранного пользователем инструмента
 * на основе подтверждённых метаданных, дневной цены на {@code asOf} и официального курса ЦБ РФ.
 */
@Component
public class RebalanceInstrumentEstimator {

    private final MarketDataClient market;
    private final ExchangeRateProvider exchangeRates;

    public RebalanceInstrumentEstimator(MarketDataClient market, ExchangeRateProvider exchangeRates) {
        this.market = market;
        this.exchangeRates = exchangeRates;
    }

    public RebalanceEvaluation.InstrumentLotEstimate estimate(
            LocalDate asOf,
            String ticker,
            String requestedIsin,
            List<LedgerValuation.HoldingBreakdown> holdings,
            List<RebalanceEvaluation.ClassRecommendation> recommendations
    ) {
        String normalizedTicker = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String effectiveIsin = requestedIsin;
        if (effectiveIsin == null) {
            var uniqueMatchingHoldings = holdings.stream()
                    .filter(h -> normalizedTicker.equals(h.ticker()) && h.isin() != null)
                    .map(LedgerValuation.HoldingBreakdown::isin)
                    .distinct()
                    .toList();
            if (uniqueMatchingHoldings.size() == 1) {
                effectiveIsin = uniqueMatchingHoldings.getFirst();
            }
        }

        InstrumentInfo info;
        try {
            info = market.instrumentInfo(normalizedTicker, effectiveIsin).orElse(null);
        } catch (MarketDataUnavailableException unavailable) {
            return unconfirmed(normalizedTicker, effectiveIsin, "market_data_unavailable");
        }
        if (info == null) {
            return unconfirmed(normalizedTicker, effectiveIsin, "instrument_metadata_unavailable");
        }

        AssetClass assetClass = classify(info);
        if (assetClass == AssetClass.UNKNOWN) {
            return unconfirmedWithMeta(info, AssetClass.UNKNOWN, "HOLD", "unknown_asset_class", null);
        }

        var matchingRec = recommendations.stream()
                .filter(r -> r.assetClass() == assetClass)
                .findFirst()
                .orElse(null);
        if (matchingRec == null || "HOLD".equals(matchingRec.action()) || matchingRec.amountRub().signum() <= 0) {
            return unconfirmedWithMeta(info, assetClass, "HOLD", "no_action_for_class", null);
        }

        String action = matchingRec.action();
        BigDecimal targetAmountRub = matchingRec.amountRub();

        var held = holdings.stream()
                .filter(h -> normalizedTicker.equals(h.ticker())
                        && (info.isin() == null || info.isin().equals(h.isin())))
                .findFirst()
                .orElse(null);
        BigDecimal heldQuantity = held == null ? null : held.quantity();

        if ("SELL".equals(action) && (held == null || heldQuantity.signum() <= 0)) {
            return unconfirmedWithMeta(info, assetClass, action, "position_not_held", heldQuantity);
        }

        MarketDataCandle candle = held != null ? held.candle() : null;
        if (candle == null) {
            if (info.isin() == null) {
                return unconfirmedWithMeta(info, assetClass, action, "missing_close", heldQuantity);
            }
            try {
                var series = market.issueHistory(info.ticker(), info.isin(), asOf, asOf).orElse(List.of());
                candle = series.stream()
                        .filter(p -> asOf.equals(p.date())
                                && LedgerValuation.isValidCandle(info.isin(), info.currency(), p, asOf, asOf))
                        .findFirst()
                        .orElse(null);
            } catch (MarketDataUnavailableException unavailable) {
                return unconfirmedWithMeta(info, assetClass, action, "market_data_unavailable", heldQuantity);
            }
        }
        if (candle == null) {
            return unconfirmedWithMeta(info, assetClass, action, "missing_close", heldQuantity);
        }

        BigDecimal unitPriceInCurrency;
        if (info.identity().isBond()) {
            var bond = candle.bondPrice();
            if (!candle.instrument().isBond() || bond == null) {
                return unconfirmedWithMeta(info, assetClass, action, "bond_nominal_mismatch", heldQuantity);
            }
            unitPriceInCurrency = bond.dirtyPrice();
        } else {
            if (candle.instrument().isBond() || candle.close() == null) {
                return unconfirmedWithMeta(info, assetClass, action, "missing_close", heldQuantity);
            }
            unitPriceInCurrency = candle.close();
        }

        Currency cur = Currency.fromCode(info.currency());
        if (cur == null) {
            return unconfirmedWithMeta(info, assetClass, action, "missing_fx", heldQuantity);
        }
        ExchangeRateProvider.Book fx = cur == Currency.RUB
                ? exchangeRates.load(Set.of(), Set.of(), Currency.RUB)
                : exchangeRates.load(Set.of(asOf), Set.of(cur), Currency.RUB);
        BigDecimal unitPriceRub = LedgerFinancials.convert(unitPriceInCurrency, info.currency(), asOf, Currency.RUB, fx);
        if (unitPriceRub == null || unitPriceRub.signum() <= 0) {
            return unconfirmedWithMeta(info, assetClass, action, "missing_fx", heldQuantity);
        }

        BigDecimal lotSizeBd = BigDecimal.valueOf(info.lotSize());
        BigDecimal lotCostRaw = unitPriceRub.multiply(lotSizeBd);
        if (lotCostRaw.signum() <= 0) {
            return unconfirmedWithMeta(info, assetClass, action, "missing_close", heldQuantity);
        }

        BigDecimal rawLots = targetAmountRub.divideToIntegralValue(lotCostRaw);
        BigDecimal effectiveLots = rawLots;
        boolean cappedByHolding = false;
        if ("SELL".equals(action) && heldQuantity != null) {
            BigDecimal maxSellLots = heldQuantity.divideToIntegralValue(lotSizeBd);
            if (maxSellLots.compareTo(rawLots) < 0) {
                effectiveLots = maxSellLots;
                cappedByHolding = true;
            }
        }

        long lotsCount = effectiveLots.longValueExact();
        BigDecimal quantity = effectiveLots.multiply(lotSizeBd);
        BigDecimal estimatedAmountRub = scale2(lotCostRaw.multiply(effectiveLots));
        BigDecimal unallocatedRub = scale2(targetAmountRub.subtract(estimatedAmountRub).max(BigDecimal.ZERO));

        return new RebalanceEvaluation.InstrumentLotEstimate(
                true,
                null,
                info.ticker(),
                info.isin(),
                assetClass,
                action,
                info.currency(),
                info.lotSize(),
                scale2(unitPriceInCurrency),
                scale2(unitPriceRub),
                scale2(lotCostRaw),
                lotsCount,
                quantity,
                estimatedAmountRub,
                unallocatedRub,
                heldQuantity,
                cappedByHolding);
    }

    private static AssetClass classify(InstrumentInfo info) {
        if (info.identity() == null) return AssetClass.UNKNOWN;
        return switch (info.identity().kind()) {
            case "share" -> AssetClass.EQUITY;
            case "bond" -> AssetClass.BOND;
            default -> AssetClass.UNKNOWN;
        };
    }

    private static RebalanceEvaluation.InstrumentLotEstimate unconfirmed(String ticker, String isin, String reason) {
        return new RebalanceEvaluation.InstrumentLotEstimate(
                false, reason, ticker, isin, null, null, null, null,
                null, null, null, null, null, null, null, null, false);
    }

    private static RebalanceEvaluation.InstrumentLotEstimate unconfirmedWithMeta(
            InstrumentInfo info, AssetClass assetClass, String action, String reason, BigDecimal heldQuantity) {
        return new RebalanceEvaluation.InstrumentLotEstimate(
                false, reason, info.ticker(), info.isin(), assetClass, action, info.currency(), info.lotSize(),
                null, null, null, null, null, null, null, heldQuantity, false);
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }
}
