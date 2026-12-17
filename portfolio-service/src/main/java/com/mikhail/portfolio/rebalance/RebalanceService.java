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
    private final LedgerValuation valuation;
    private final ExchangeRateProvider exchangeRates;
    private final RebalanceInstrumentEstimator instrumentEstimator;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final BrokerRebalancePortfolio brokerPortfolio;

    public RebalanceService(LedgerAnalyticsRepository analyticsRepository,
                            RebalanceRepository targetRepository,
                            LedgerValuation valuation,
                            ExchangeRateProvider exchangeRates,
                            RebalanceInstrumentEstimator instrumentEstimator,
                            org.springframework.transaction.support.TransactionTemplate transactions,
                            BrokerRebalancePortfolio brokerPortfolio) {
        this.analyticsRepository = analyticsRepository;
        this.targetRepository = targetRepository;
        this.valuation = valuation;
        this.exchangeRates = exchangeRates;
        this.instrumentEstimator = instrumentEstimator;
        this.transactions = transactions;
        this.brokerPortfolio = brokerPortfolio;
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

    public RebalanceEvaluation evaluate(long ownerId, UUID accountId, RebalanceMode mode, LocalDate asOf,
                                        BigDecimal budgetRub, String ticker, String isin) {
        // Broker RPC and the post-response revocation check run outside a database transaction.
        var initialScope = analyticsRepository.scope(ownerId, accountId);
        if (!initialScope.manual()) {
            return evaluateBroker(ownerId, initialScope, accountId, mode, asOf, budgetRub);
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions.getTransactionManager());
        tx.setReadOnly(true);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return java.util.Objects.requireNonNull(tx.execute(status -> {
            var scope = analyticsRepository.scope(ownerId, accountId);
            var targetView = targetRepository.findTarget(ownerId, accountId)
                    .orElseGet(() -> RebalanceTargetView.unconfigured(accountId));
            Facts facts = analyticsRepository.factsForValuation(scope, asOf);
            ExchangeRateProvider.Book fx = loadRatesForDay(facts, asOf);
            LedgerValuation.DayBreakdown breakdown = valuation.evaluateDay(facts, asOf, fx, false);
            return evaluateBreakdown(accountId, scope.mode(), asOf, mode, budgetRub, ticker, isin, targetView, breakdown,
                    true);
        }));
    }

    private RebalanceEvaluation evaluateBroker(long ownerId, LedgerAnalyticsRepository.Scope scope, UUID accountId,
                                               RebalanceMode mode, LocalDate asOf, BigDecimal budgetRub) {
        var targetView = targetRepository.findTarget(ownerId, accountId)
                .orElseGet(() -> RebalanceTargetView.unconfigured(accountId));
        LocalDate today = LocalDate.now(com.mikhail.common.marketdata.MarketCalendar.MOSCOW);
        if (!today.equals(asOf)) {
            return blocked(accountId, scope.mode(), asOf, mode, targetView, "current_snapshot_only",
                    "Для брокерского счёта доступен расчёт только по текущему составу, а не по ценам на прошлую дату.");
        }
        // currentPortfolio performs the post-RPC revocation check outside a database transaction.
        BrokerRebalancePortfolio.Result current;
        try {
            current = brokerPortfolio.read(ownerId, accountId);
        } catch (RuntimeException unavailable) {
            return blocked(accountId, scope.mode(), asOf, mode, targetView, "broker_snapshot_unavailable",
                    "Текущий состав брокера недоступен или доступ отозван. Журнал и календарь остаются доступными.");
        }
        return RebalanceRuleEngine.evaluateBroker(accountId, scope.mode(), asOf, mode, budgetRub, targetView, current);
    }

    private RebalanceEvaluation evaluateBreakdown(UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode,
                                                  BigDecimal budgetRub, String ticker, String isin,
                                                  RebalanceTargetView targetView, LedgerValuation.DayBreakdown breakdown,
                                                  boolean withInstrumentEstimate) {
        String normalizedTicker = ticker == null || ticker.isBlank() ? null : ticker.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedIsin = isin == null || isin.isBlank() ? null : isin.trim().toUpperCase(java.util.Locale.ROOT);
        return RebalanceRuleEngine.evaluate(accountId, accountMode, asOf, mode, budgetRub, targetView, breakdown,
                !withInstrumentEstimate || normalizedTicker == null ? null : recommendations -> instrumentEstimator.estimate(
                        asOf, normalizedTicker, normalizedIsin, breakdown.holdings(), recommendations));
    }

    private static RebalanceEvaluation blocked(UUID accountId, String accountMode, LocalDate asOf, RebalanceMode mode,
                                               RebalanceTargetView target, String reason, String warning) {
        return new RebalanceEvaluation(accountId, accountMode, asOf, "RUB", mode, "blocked", reason, target,
                null, null, null, null, null, null, false, false, false, false, null,
                List.of(), List.of(), List.of(), null, List.of(warning));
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
