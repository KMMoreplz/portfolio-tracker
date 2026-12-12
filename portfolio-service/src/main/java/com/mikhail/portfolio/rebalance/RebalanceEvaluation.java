package com.mikhail.portfolio.rebalance;

import com.mikhail.common.domain.AssetClass;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Полный результат оценки портфеля и расчёта ребалансировки в базовой валюте RUB.
 */
public record RebalanceEvaluation(
        UUID accountId,
        String accountMode,
        LocalDate asOf,
        String currency,
        RebalanceMode mode,
        String status,
        String reason,
        RebalanceTargetView target,
        BigDecimal equityValueRub,
        BigDecimal bondValueRub,
        BigDecimal securitiesValueRub,
        BigDecimal freeCashRub,
        BigDecimal totalAccountValueRub,
        BigDecimal effectiveBudgetRub,
        boolean budgetFromFreeCash,
        boolean actionNeeded,
        boolean withinThreshold,
        boolean partialAlignment,
        BigDecimal requiredExtraBudgetRub,
        List<ClassBreakdown> classes,
        List<ClassRecommendation> recommendations,
        List<HoldingItem> holdings,
        InstrumentLotEstimate instrumentEstimate,
        List<String> warnings
) {

    public record ClassBreakdown(
            AssetClass assetClass,
            BigDecimal valueRub,
            BigDecimal currentSharePercent,
            Integer targetSharePercent,
            BigDecimal deviationPp,
            BigDecimal projectedValueRub,
            BigDecimal projectedSharePercent
    ) {
    }

    public record ClassRecommendation(
            AssetClass assetClass,
            String action,
            BigDecimal amountRub
    ) {
    }

    public record HoldingItem(
            long instrumentId,
            String ticker,
            String isin,
            AssetClass assetClass,
            BigDecimal quantity,
            String tradingCurrency,
            BigDecimal valueRub
    ) {
    }

    public record InstrumentLotEstimate(
            boolean confirmed,
            String reason,
            String ticker,
            String isin,
            AssetClass assetClass,
            String action,
            String currency,
            Integer lotSize,
            BigDecimal unitPriceInCurrency,
            BigDecimal unitPriceRub,
            BigDecimal lotCostRub,
            Long lots,
            BigDecimal quantity,
            BigDecimal estimatedAmountRub,
            BigDecimal unallocatedRub,
            BigDecimal heldQuantity,
            boolean cappedByHolding
    ) {
    }
}
