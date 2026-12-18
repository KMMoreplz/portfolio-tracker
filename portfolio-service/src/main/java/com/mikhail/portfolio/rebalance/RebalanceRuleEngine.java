package com.mikhail.portfolio.rebalance;

import com.mikhail.common.domain.AssetClass;
import com.mikhail.portfolio.analytics.LedgerValuation;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Детерминированный расчёт отклонений и рекомендаций по классам активов в базовой валюте RUB.
 * Свободные денежные средства не входят в знаменатель долей (equityValueRub + bondValueRub).
 */
public final class RebalanceRuleEngine {

    private static final MathContext MATH = MathContext.DECIMAL64;
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal ZERO_2 = new BigDecimal("0.00");

    private RebalanceRuleEngine() {
    }

    public static RebalanceEvaluation evaluate(
            UUID accountId,
            String accountMode,
            LocalDate asOf,
            RebalanceMode mode,
            BigDecimal explicitBudgetRub,
            RebalanceTargetView target,
            LedgerValuation.DayBreakdown breakdown,
            Function<List<RebalanceEvaluation.ClassRecommendation>, RebalanceEvaluation.InstrumentLotEstimate> lotEstimator
    ) {
        return evaluate(accountId, accountMode, asOf, mode, explicitBudgetRub, target, breakdown, lotEstimator, null);
    }

    static RebalanceEvaluation evaluateBroker(UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode,
                                              BigDecimal budget, RebalanceTargetView target,
                                              BrokerRebalancePortfolio.Result snapshot) {
        return evaluate(accountId, accountMode, asOf, mode, budget, target, snapshot.breakdown(), null, snapshot.totals())
                .withBrokerSnapshot(snapshot.receivedAt(), scale2Nullable(snapshot.totals().funds()));
    }

    private static RebalanceEvaluation evaluate(
            UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode, BigDecimal explicitBudgetRub,
            RebalanceTargetView target, LedgerValuation.DayBreakdown breakdown,
            Function<List<RebalanceEvaluation.ClassRecommendation>, RebalanceEvaluation.InstrumentLotEstimate> lotEstimator,
            BrokerRebalancePortfolio.Totals brokerTotals
    ) {
        List<RebalanceEvaluation.HoldingItem> holdingItems = breakdown.holdings().stream()
                .map(h -> new RebalanceEvaluation.HoldingItem(
                        h.instrumentId(),
                        h.sourceInstrumentId(),
                        h.ticker(),
                        h.isin(),
                        h.assetClass(),
                        h.quantity(),
                        h.tradingCurrency(),
                        h.valueRub() == null ? null : scale2(h.valueRub()), h.instrumentName()))
                .toList();

        if (breakdown.gapReason() != null) {
            if (brokerTotals != null) {
                return blockedWithTotals(accountId, accountMode, asOf, mode, breakdown.gapReason(), target,
                        scale2Nullable(brokerTotals.equity()), scale2Nullable(brokerTotals.bond()),
                        scale2Nullable(brokerTotals.securities()), scale2Nullable(breakdown.freeCashRub()),
                        scale2Nullable(brokerTotals.account()), holdingItems);
            }
            boolean cashOnly = "no_securities".equals(breakdown.gapReason());
            BigDecimal freeCash = breakdown.freeCashRub() == null ? null : scale2(breakdown.freeCashRub());
            BigDecimal equity = knownClassTotal(breakdown.holdings(), AssetClass.EQUITY);
            BigDecimal bond = knownClassTotal(breakdown.holdings(), AssetClass.BOND);
            boolean completeSecurities = !breakdown.holdings().isEmpty() && breakdown.holdings().stream()
                    .allMatch(h -> h.assetClass() != AssetClass.UNKNOWN && h.valueRub() != null);
            BigDecimal securities = completeSecurities ? scale2(equity.add(bond)) : cashOnly ? ZERO_2 : null;
            BigDecimal total = securities != null && freeCash != null ? securities.add(freeCash) : cashOnly ? freeCash : null;
            List<String> warnings = cashOnly
                    ? List.of("На счёте есть только свободные денежные средства без открытых позиций; доли классов активов не определены.")
                    : List.of();
            return new RebalanceEvaluation(
                    accountId, accountMode, asOf, "RUB", mode,
                    "blocked", breakdown.gapReason(), target,
                    equity, bond, securities, freeCash, total,
                    null, false, false, false, false, null,
                    List.of(), List.of(), holdingItems, null, warnings, shareBase(equity, bond));
        }

        BigDecimal equityRaw = BigDecimal.ZERO;
        BigDecimal bondRaw = BigDecimal.ZERO;
        if (brokerTotals != null) {
            equityRaw = brokerTotals.equity();
            bondRaw = brokerTotals.bond();
        } else {
            for (var holding : breakdown.holdings()) {
                if (holding.assetClass() == AssetClass.EQUITY) {
                    equityRaw = equityRaw.add(holding.valueRub());
                } else if (holding.assetClass() == AssetClass.BOND) {
                    bondRaw = bondRaw.add(holding.valueRub());
                } else {
                    return blockedWithTotals(accountId, accountMode, asOf, mode, "unknown_asset_class", target,
                            null, null, null, scale2Nullable(breakdown.freeCashRub()), null, holdingItems);
                }
            }

        }

        BigDecimal securitiesRaw = equityRaw.add(bondRaw);
        BigDecimal freeCashRaw = breakdown.freeCashRub() == null ? BigDecimal.ZERO : breakdown.freeCashRub();
        BigDecimal freeCash2 = brokerTotals == null ? scale2(freeCashRaw) : scale2Nullable(breakdown.freeCashRub());
        BigDecimal equity2 = scale2(equityRaw);
        BigDecimal bond2 = scale2(bondRaw);
        // База долей — только акции и облигации. Сумма всех бумаг (включая фонды) остаётся отдельной величиной.
        BigDecimal securities2 = brokerTotals == null ? equity2.add(bond2) : scale2Nullable(brokerTotals.securities());
        BigDecimal totalAccount2 = brokerTotals == null ? securities2.add(freeCash2) : scale2Nullable(brokerTotals.account());

        if (securitiesRaw.signum() <= 0) {
            boolean fundsPresent = brokerTotals != null
                    && ((brokerTotals.funds() != null && brokerTotals.funds().signum() != 0)
                        || breakdown.holdings().stream().anyMatch(h -> h.assetClass() == AssetClass.UNKNOWN));
            if (fundsPresent) {
                return blockedWithTotals(accountId, accountMode, asOf, mode, "no_equity_or_bond", target,
                        ZERO_2, ZERO_2, securities2, freeCash2, totalAccount2, holdingItems,
                        List.of("Нет акций и облигаций для распределения: фонды и деньги не входят в доли правила."));
            }
            String reason = freeCashRaw.signum() > 0 ? "no_securities" : "empty_portfolio";
            return blockedWithTotals(accountId, accountMode, asOf, mode, reason, target,
                    ZERO_2, ZERO_2, ZERO_2, freeCash2, brokerTotals == null ? freeCash2 : totalAccount2, holdingItems);
        }

        if (target == null || !target.configured() || target.equityPercent() == null || target.bondPercent() == null) {
            return blockedWithTotals(accountId, accountMode, asOf, mode, "target_not_configured", target,
                    equity2, bond2, securities2, freeCash2, totalAccount2, holdingItems);
        }

        BigDecimal targetEq = BigDecimal.valueOf(target.equityPercent());
        BigDecimal targetBond = BigDecimal.valueOf(target.bondPercent());
        BigDecimal thresholdPp = target.deviationThresholdPp() == null
                ? RebalanceTargetView.DEFAULT_DEVIATION_THRESHOLD_PP
                : target.deviationThresholdPp();
        BigDecimal minAmount = target.minAmountRub() == null
                ? RebalanceTargetView.DEFAULT_MIN_AMOUNT_RUB
                : target.minAmountRub();

        BigDecimal eqShareExact = equityRaw.multiply(HUNDRED).divide(securitiesRaw, MATH);
        BigDecimal eqDevExact = eqShareExact.subtract(targetEq, MATH);
        boolean withinThreshold = eqDevExact.abs().compareTo(thresholdPp) <= 0;

        BigDecimal eqShareDisplay = scale2(eqShareExact);
        BigDecimal bondShareDisplay = HUNDRED.subtract(eqShareDisplay);
        BigDecimal eqDevDisplay = eqShareDisplay.subtract(targetEq);
        BigDecimal bondDevDisplay = bondShareDisplay.subtract(targetBond);

        boolean budgetFromFreeCash = mode == RebalanceMode.CONTRIBUTION && explicitBudgetRub == null;
        boolean budgetUnknown = budgetFromFreeCash && freeCash2 == null;
        if (!withinThreshold && budgetUnknown) {
            var actual = List.of(
                    new RebalanceEvaluation.ClassBreakdown(AssetClass.EQUITY, equity2, eqShareDisplay,
                            target.equityPercent(), eqDevDisplay, null, null),
                    new RebalanceEvaluation.ClassBreakdown(AssetClass.BOND, bond2, bondShareDisplay,
                            target.bondPercent(), bondDevDisplay, null, null));
            return new RebalanceEvaluation(accountId, accountMode, asOf, "RUB", mode,
                    "blocked", "broker_cash_unavailable", target, equity2, bond2, securities2, null, totalAccount2,
                    null, false, false, false, false, null, actual, List.of(), holdingItems, null, List.of(),
                    shareBase(equity2, bond2));
        }
        BigDecimal budget = explicitBudgetRub != null
                ? scale2(explicitBudgetRub)
                : (mode == RebalanceMode.CONTRIBUTION ? scale2(freeCashRaw.max(BigDecimal.ZERO)) : ZERO_2);

        List<String> warnings = new ArrayList<>();
        if (explicitBudgetRub != null && freeCash2 == null) {
            warnings.add("В расчёте использован заданный бюджет; свободный денежный остаток не подтверждён.");
        } else if (explicitBudgetRub != null && scale2(explicitBudgetRub).compareTo(freeCash2) > 0) {
            warnings.add("Заданный бюджет пополнения превышает текущий свободный остаток средств на счёте ("
                    + freeCash2.toPlainString() + " ₽).");
        }
        if (freeCashRaw.signum() < 0 && mode == RebalanceMode.CONTRIBUTION && explicitBudgetRub == null) {
            warnings.add("Свободный остаток средств отрицательный; доступный бюджет пополнения принят равным 0.00 ₽.");
        }

        BigDecimal recEq = ZERO_2;
        BigDecimal recBond = ZERO_2;
        String status;
        String reason = null;
        boolean actionNeeded = false;
        boolean partialAlignment = false;
        BigDecimal requiredExtraBudgetRub = null;

        if (withinThreshold) {
            status = "within_threshold";
            reason = "within_threshold";
        } else {
            BigDecimal targetTotalRaw = securitiesRaw.add(budget);
            BigDecimal desiredEqRaw = targetTotalRaw.multiply(targetEq).divide(HUNDRED, MATH);
            BigDecimal desiredBondRaw = targetTotalRaw.multiply(targetBond).divide(HUNDRED, MATH);
            BigDecimal rawDeltaEq = desiredEqRaw.subtract(equityRaw);
            BigDecimal rawDeltaBond = desiredBondRaw.subtract(bondRaw);

            if (mode == RebalanceMode.CONTRIBUTION) {
                if (budget.signum() == 0) {
                    status = "no_action";
                    reason = "empty_budget";
                    warnings.add("Отклонение превышает порог, но бюджет пополнения равен 0.00 ₽; продажа в режиме долива запрещена.");
                } else if (budget.compareTo(minAmount) < 0) {
                    status = "no_action";
                    reason = "below_min_amount";
                    warnings.add("Доступный бюджет (" + budget.toPlainString() + " ₽) меньше минимальной суммы операции ("
                            + scale2(minAmount).toPlainString() + " ₽).");
                } else if (rawDeltaEq.signum() >= 0 && rawDeltaBond.signum() >= 0) {
                    BigDecimal legEq = scale2(rawDeltaEq);
                    BigDecimal legBond = budget.subtract(legEq);
                    if (legBond.signum() < 0) {
                        legBond = ZERO_2;
                        legEq = budget;
                    }
                    if (legEq.signum() > 0 && legEq.compareTo(minAmount) < 0 && legBond.compareTo(minAmount) >= 0) {
                        recEq = ZERO_2;
                        recBond = budget;
                    } else if (legBond.signum() > 0 && legBond.compareTo(minAmount) < 0 && legEq.compareTo(minAmount) >= 0) {
                        recEq = budget;
                        recBond = ZERO_2;
                    } else if (legEq.compareTo(minAmount) < 0 && legBond.compareTo(minAmount) < 0) {
                        if (rawDeltaEq.compareTo(rawDeltaBond) >= 0) {
                            recEq = budget;
                            recBond = ZERO_2;
                        } else {
                            recEq = ZERO_2;
                            recBond = budget;
                        }
                    } else {
                        recEq = legEq;
                        recBond = legBond;
                    }
                    status = "action_required";
                    actionNeeded = true;
                } else {
                    boolean equityOverweight = rawDeltaEq.signum() < 0;
                    if (equityOverweight) {
                        recEq = ZERO_2;
                        recBond = budget;
                    } else {
                        recEq = budget;
                        recBond = ZERO_2;
                    }
                    actionNeeded = true;
                    partialAlignment = true;
                    status = "partial_alignment";
                    requiredExtraBudgetRub = computeExtraBudgetForExactTarget(
                            equityOverweight ? equityRaw : bondRaw,
                            equityOverweight ? target.equityPercent() : target.bondPercent(),
                            securitiesRaw.add(budget));
                    if (requiredExtraBudgetRub != null) {
                        warnings.add("Частичное выравнивание без продаж: даже при направлении всего бюджета в отстающий класс для точного достижения цели не хватает ещё "
                                + requiredExtraBudgetRub.toPlainString() + " ₽ (или используйте режим переноса).");
                    } else {
                        warnings.add("Частичное выравнивание без продаж: полностью свести к нулю долю класса без продажи невозможно.");
                    }
                }
            } else {
                // TRANSFER mode
                if (rawDeltaEq.signum() < 0) {
                    BigDecimal sellAmount = scale2(rawDeltaEq.abs());
                    BigDecimal buyAmount = budget.add(sellAmount);
                    if (sellAmount.compareTo(minAmount) < 0 && budget.compareTo(minAmount) < 0) {
                        status = "no_action";
                        reason = "below_min_amount";
                    } else if (sellAmount.compareTo(minAmount) < 0) {
                        recEq = ZERO_2;
                        recBond = budget;
                        status = "action_required";
                        actionNeeded = true;
                    } else {
                        recEq = sellAmount.negate();
                        recBond = buyAmount;
                        status = "action_required";
                        actionNeeded = true;
                    }
                } else if (rawDeltaBond.signum() < 0) {
                    BigDecimal sellAmount = scale2(rawDeltaBond.abs());
                    BigDecimal buyAmount = budget.add(sellAmount);
                    if (sellAmount.compareTo(minAmount) < 0 && budget.compareTo(minAmount) < 0) {
                        status = "no_action";
                        reason = "below_min_amount";
                    } else if (sellAmount.compareTo(minAmount) < 0) {
                        recEq = budget;
                        recBond = ZERO_2;
                        status = "action_required";
                        actionNeeded = true;
                    } else {
                        recEq = buyAmount;
                        recBond = sellAmount.negate();
                        status = "action_required";
                        actionNeeded = true;
                    }
                } else {
                    BigDecimal legEq = scale2(rawDeltaEq);
                    BigDecimal legBond = budget.subtract(legEq);
                    if (legBond.signum() < 0) {
                        legBond = ZERO_2;
                        legEq = budget;
                    }
                    if (budget.compareTo(minAmount) < 0) {
                        status = "no_action";
                        reason = "below_min_amount";
                    } else {
                        recEq = legEq;
                        recBond = legBond;
                        status = "action_required";
                        actionNeeded = true;
                    }
                }
                if (actionNeeded && (recEq.signum() < 0 || recBond.signum() < 0)) {
                    warnings.add("В расчёт включена продажа избыточного класса: комиссии брокера, налоги, спред и округление до целых лотов не удержаны.");
                }
            }
        }

        if (mode == RebalanceMode.TRANSFER && warnings.stream().noneMatch(w -> w.toLowerCase().contains("комисси"))) {
            warnings.add("Расчёт выполнен в рублях без удержания комиссий брокера, налогов, спреда и округления до лотов.");
        }

        BigDecimal projectedEqRaw = equityRaw.add(recEq);
        BigDecimal projectedBondRaw = bondRaw.add(recBond);
        BigDecimal projectedTotalRaw = projectedEqRaw.add(projectedBondRaw);
        BigDecimal projectedEqShare = projectedTotalRaw.signum() > 0
                ? scale2(projectedEqRaw.multiply(HUNDRED).divide(projectedTotalRaw, MATH))
                : eqShareDisplay;
        BigDecimal projectedBondShare = HUNDRED.subtract(projectedEqShare);

        List<RebalanceEvaluation.ClassBreakdown> classes = List.of(
                new RebalanceEvaluation.ClassBreakdown(
                        AssetClass.EQUITY, equity2, eqShareDisplay, target.equityPercent(),
                        eqDevDisplay, scale2(projectedEqRaw), projectedEqShare),
                new RebalanceEvaluation.ClassBreakdown(
                        AssetClass.BOND, bond2, bondShareDisplay, target.bondPercent(),
                        bondDevDisplay, scale2(projectedBondRaw), projectedBondShare));

        List<RebalanceEvaluation.ClassRecommendation> recommendations = List.of(
                new RebalanceEvaluation.ClassRecommendation(AssetClass.EQUITY, actionLabel(recEq), recEq.abs()),
                new RebalanceEvaluation.ClassRecommendation(AssetClass.BOND, actionLabel(recBond), recBond.abs()));

        RebalanceEvaluation.InstrumentLotEstimate estimate =
                actionNeeded && lotEstimator != null ? lotEstimator.apply(recommendations) : null;

        return new RebalanceEvaluation(
                accountId, accountMode, asOf, "RUB", mode,
                status, reason, target,
                equity2, bond2, securities2, freeCash2, totalAccount2,
                budgetUnknown ? null : budget, budgetFromFreeCash && !budgetUnknown, actionNeeded, withinThreshold, partialAlignment,
                requiredExtraBudgetRub, classes, recommendations, holdingItems, estimate, List.copyOf(warnings),
                shareBase(equity2, bond2));
    }

    private static RebalanceEvaluation blockedWithTotals(
            UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode, String reason,
            RebalanceTargetView target, BigDecimal equity, BigDecimal bond, BigDecimal securities,
            BigDecimal freeCash, BigDecimal total, List<RebalanceEvaluation.HoldingItem> holdingItems) {
        return blockedWithTotals(accountId, accountMode, asOf, mode, reason, target, equity, bond, securities,
                freeCash, total, holdingItems, List.of());
    }

    private static RebalanceEvaluation blockedWithTotals(
            UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode, String reason,
            RebalanceTargetView target, BigDecimal equity, BigDecimal bond, BigDecimal securities,
            BigDecimal freeCash, BigDecimal total, List<RebalanceEvaluation.HoldingItem> holdingItems,
            List<String> warnings) {
        return new RebalanceEvaluation(
                accountId, accountMode, asOf, "RUB", mode,
                "blocked", reason, target,
                equity, bond, securities, freeCash, total,
                null, false, false, false, false, null,
                List.of(), List.of(), holdingItems, null, warnings, shareBase(equity, bond));
    }

    /** База долей: только акции и облигации. Фонды и деньги в неё не входят. */
    private static BigDecimal shareBase(BigDecimal equity, BigDecimal bond) {
        return equity == null || bond == null ? null : equity.add(bond);
    }

    private static BigDecimal knownClassTotal(List<LedgerValuation.HoldingBreakdown> holdings, AssetClass assetClass) {
        var rows = holdings.stream().filter(h -> h.assetClass() == assetClass).toList();
        if (rows.stream().anyMatch(h -> h.valueRub() == null)) return null;
        return scale2(rows.stream().map(LedgerValuation.HoldingBreakdown::valueRub)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private static BigDecimal computeExtraBudgetForExactTarget(
            BigDecimal overweightValueRaw, int overweightTargetPct, BigDecimal securitiesAfterBudgetRaw) {
        if (overweightTargetPct <= 0) {
            return null;
        }
        BigDecimal totalNeeded = overweightValueRaw.multiply(HUNDRED)
                .divide(BigDecimal.valueOf(overweightTargetPct), MATH);
        BigDecimal extra = totalNeeded.subtract(securitiesAfterBudgetRaw);
        return extra.signum() > 0 ? scale2(extra) : ZERO_2;
    }

    private static String actionLabel(BigDecimal delta) {
        int sign = delta.signum();
        if (sign > 0) return "BUY";
        if (sign < 0) return "SELL";
        return "HOLD";
    }

    private static BigDecimal scale2Nullable(BigDecimal value) {
        return value == null ? null : scale2(value);
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }
}
