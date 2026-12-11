package com.mikhail.portfolio.rebalance;

import com.mikhail.common.domain.Currency;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Facts;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Money;
import com.mikhail.portfolio.analytics.LedgerValuation;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Сервис настройки целевой структуры портфеля и расчёта ребалансировки.
 * Не изменяет журнал операций и не инициирует торговых действий.
 */
@Service
public class RebalanceService {

    private final LedgerAnalyticsRepository analyticsRepository;
    private final RebalanceRepository targetRepository;
    private final RebalanceBrokerImportGuard importGuard;
    private final LedgerValuation valuation;
    private final ExchangeRateProvider exchangeRates;
    private final RebalanceInstrumentEstimator instrumentEstimator;

    public RebalanceService(LedgerAnalyticsRepository analyticsRepository,
                            RebalanceRepository targetRepository,
                            RebalanceBrokerImportGuard importGuard,
                            LedgerValuation valuation,
                            ExchangeRateProvider exchangeRates,
                            RebalanceInstrumentEstimator instrumentEstimator) {
        this.analyticsRepository = analyticsRepository;
        this.targetRepository = targetRepository;
        this.importGuard = importGuard;
        this.valuation = valuation;
        this.exchangeRates = exchangeRates;
        this.instrumentEstimator = instrumentEstimator;
    }

    @Transactional(readOnly = true)
    public RebalanceTargetView target(long ownerId, UUID accountId) {
        analyticsRepository.scope(ownerId, accountId);
        return targetRepository.findTarget(ownerId, accountId)
                .orElseGet(() -> RebalanceTargetView.unconfigured(accountId));
    }

    @Transactional
    public RebalanceTargetView saveTarget(long ownerId, UUID accountId, UpdateRebalanceTargetRequest request) {
        analyticsRepository.scope(ownerId, accountId);
        if (request.equityPercent() + request.bondPercent() != 100) {
            throw new IllegalArgumentException("Сумма целевых долей акций и облигаций должна быть равна 100%");
        }
        BigDecimal threshold = request.deviationThresholdPp() == null
                ? RebalanceTargetView.DEFAULT_DEVIATION_THRESHOLD_PP
                : request.deviationThresholdPp().setScale(2, java.math.RoundingMode.UNNECESSARY);
        BigDecimal minAmount = request.minAmountRub() == null
                ? RebalanceTargetView.DEFAULT_MIN_AMOUNT_RUB
                : request.minAmountRub().setScale(2, java.math.RoundingMode.UNNECESSARY);
        return targetRepository.upsertTarget(ownerId, accountId, request.equityPercent(), request.bondPercent(),
                threshold, minAmount);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RebalanceEvaluation evaluate(long ownerId, UUID accountId, RebalanceMode mode, LocalDate asOf,
                                        BigDecimal budgetRub, String ticker, String isin) {
        var scope = analyticsRepository.scope(ownerId, accountId);
        var targetView = targetRepository.findTarget(ownerId, accountId)
                .orElseGet(() -> RebalanceTargetView.unconfigured(accountId));

        var importBlock = importGuard.blockReason(ownerId, accountId, scope);
        if (importBlock.isPresent()) {
            return new RebalanceEvaluation(
                    accountId, scope.mode(), asOf, "RUB", mode,
                    "blocked", importBlock.get(), targetView,
                    null, null, null, null, null,
                    null, false, false, false, false, null,
                    List.of(), List.of(), List.of(), null,
                    List.of("Расчёт заблокирован до полного завершения и сверки импорта брокера."));
        }

        Facts facts = analyticsRepository.factsForValuation(scope, asOf);
        ExchangeRateProvider.Book fx = loadRatesForDay(facts, asOf);
        LedgerValuation.DayBreakdown breakdown = valuation.evaluateDay(facts, asOf, fx, !scope.manual());

        String normalizedTicker = ticker == null || ticker.isBlank() ? null : ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedIsin = isin == null || isin.isBlank() ? null : isin.trim().toUpperCase(java.util.Locale.ROOT);

        return RebalanceRuleEngine.evaluate(
                accountId,
                scope.mode(),
                asOf,
                mode,
                budgetRub,
                targetView,
                breakdown,
                normalizedTicker == null ? null
                        : recommendations -> instrumentEstimator.estimate(
                                asOf, normalizedTicker, normalizedIsin, breakdown.holdings(), recommendations));
    }

    private ExchangeRateProvider.Book loadRatesForDay(Facts facts, LocalDate day) {
        Set<Currency> currencies = new HashSet<>();
        facts.instruments().forEach(inst -> addNonRubCurrency(currencies, inst.currency()));
        facts.money().stream().filter(Money::confirmed).forEach(m -> addNonRubCurrency(currencies, m.currency()));
        facts.events().forEach(e -> addNonRubCurrency(currencies, e.nominalCurrency()));
        return currencies.isEmpty()
                ? exchangeRates.load(Set.of(), Set.of(), Currency.RUB)
                : exchangeRates.load(Set.of(day), currencies, Currency.RUB);
    }

    private static void addNonRubCurrency(Set<Currency> target, String code) {
        var c = Currency.fromCode(code);
        if (c != null && c != Currency.RUB) {
            target.add(c);
        }
    }
}
