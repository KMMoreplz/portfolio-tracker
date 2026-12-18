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
        List<String> warnings,
        String snapshotAt,
        BigDecimal fundsValueRub,
        BigDecimal shareBaseRub
) {
    public RebalanceEvaluation(UUID accountId, String accountMode, LocalDate asOf, String currency, RebalanceMode mode,
                               String status, String reason, RebalanceTargetView target, BigDecimal equityValueRub,
                               BigDecimal bondValueRub, BigDecimal securitiesValueRub, BigDecimal freeCashRub,
                               BigDecimal totalAccountValueRub, BigDecimal effectiveBudgetRub, boolean budgetFromFreeCash,
                               boolean actionNeeded, boolean withinThreshold, boolean partialAlignment,
                               BigDecimal requiredExtraBudgetRub, List<ClassBreakdown> classes,
                               List<ClassRecommendation> recommendations, List<HoldingItem> holdings,
                               InstrumentLotEstimate instrumentEstimate, List<String> warnings) {
        this(accountId, accountMode, asOf, currency, mode, status, reason, target, equityValueRub, bondValueRub,
                securitiesValueRub, freeCashRub, totalAccountValueRub, effectiveBudgetRub, budgetFromFreeCash,
                actionNeeded, withinThreshold, partialAlignment, requiredExtraBudgetRub, classes, recommendations,
                holdings, instrumentEstimate, warnings, null, null, null);
    }

    public RebalanceEvaluation(UUID accountId, String accountMode, LocalDate asOf, String currency, RebalanceMode mode,
                               String status, String reason, RebalanceTargetView target, BigDecimal equityValueRub,
                               BigDecimal bondValueRub, BigDecimal securitiesValueRub, BigDecimal freeCashRub,
                               BigDecimal totalAccountValueRub, BigDecimal effectiveBudgetRub, boolean budgetFromFreeCash,
                               boolean actionNeeded, boolean withinThreshold, boolean partialAlignment,
                               BigDecimal requiredExtraBudgetRub, List<ClassBreakdown> classes,
                               List<ClassRecommendation> recommendations, List<HoldingItem> holdings,
                               InstrumentLotEstimate instrumentEstimate, List<String> warnings,
                               BigDecimal shareBaseRub) {
        this(accountId, accountMode, asOf, currency, mode, status, reason, target, equityValueRub, bondValueRub,
                securitiesValueRub, freeCashRub, totalAccountValueRub, effectiveBudgetRub, budgetFromFreeCash,
                actionNeeded, withinThreshold, partialAlignment, requiredExtraBudgetRub, classes, recommendations,
                holdings, instrumentEstimate, warnings, null, null, shareBaseRub);
    }

    public RebalanceEvaluation withBrokerSnapshot(String receivedAt, BigDecimal fundsValueRub) {
        return new RebalanceEvaluation(accountId, accountMode, asOf, currency, mode, status, reason, target,
                equityValueRub, bondValueRub, securitiesValueRub, freeCashRub, totalAccountValueRub, effectiveBudgetRub,
                budgetFromFreeCash, actionNeeded, withinThreshold, partialAlignment, requiredExtraBudgetRub, classes,
                recommendations, holdings, instrumentEstimate, warnings, receivedAt, fundsValueRub, shareBaseRub);
    }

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
            Long instrumentId,
            String sourceInstrumentId,
            String ticker,
            String isin,
            AssetClass assetClass,
            BigDecimal quantity,
            String tradingCurrency,
            BigDecimal valueRub,
            String instrumentName
    ) {
        public HoldingItem(Long instrumentId, String ticker, String isin, AssetClass assetClass,
                           BigDecimal quantity, String tradingCurrency, BigDecimal valueRub) {
            this(instrumentId, null, ticker, isin, assetClass, quantity, tradingCurrency, valueRub, null);
        }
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
