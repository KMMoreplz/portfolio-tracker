package com.mikhail.portfolio.analytics;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.McftrHistory;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.*;
import com.mikhail.portfolio.analytics.LedgerValuation.*;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class LedgerAnalyticsService {
    private static final ObjectMapper DEFAULT_JSON = new ObjectMapper();

    private final LedgerAnalyticsRepository repository;
    private final ExchangeRateProvider exchangeRates;
    private final LedgerValuation valuation;
    private final MarketDataClient market;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final ObjectMapper json;

    LedgerAnalyticsService(LedgerAnalyticsRepository repository, ExchangeRateProvider exchangeRates,
                           LedgerValuation valuation, MarketDataClient market,
                           PlatformTransactionManager transactionManager) {
        this(repository, exchangeRates, valuation, market, transactionManager, DEFAULT_JSON);
    }

    @Autowired
    LedgerAnalyticsService(LedgerAnalyticsRepository repository, ExchangeRateProvider exchangeRates,
                           LedgerValuation valuation, MarketDataClient market,
                           PlatformTransactionManager transactionManager, ObjectMapper json) {
        this.repository = repository;
        this.exchangeRates = exchangeRates;
        this.valuation = valuation;
        this.market = market;
        this.json = json == null ? DEFAULT_JSON : json;
        var rtx = new TransactionTemplate(transactionManager);
        rtx.setReadOnly(true);
        rtx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readTx = rtx;
        var wtx = new TransactionTemplate(transactionManager);
        wtx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.writeTx = wtx;
    }

    @Transactional(readOnly = true)
    public List<LedgerAnalyticsRepository.Account> accounts(long owner) { return repository.accounts(owner); }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerFinancials.Result summary(long owner, UUID account, LocalDate day) {
        var facts = repository.facts(owner, account, day);
        var days = List.of(day);
        var fx = rates(facts, days, null);
        var value = valuation.calculate(facts, days, fx).values().get(day);
        return LedgerFinancials.summarize(facts, day, Currency.RUB, fx, value, firstFact(facts));
    }

    public record Xirr(String status, String reason, String mode, LocalDate from, LocalDate through,
                       String currency, String method, String annualRate, String residual) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BenchmarkPoint(LocalDate date, String value) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Benchmark(String status, String reason, String series, String source, String currency, String method,
                            LocalDate from, LocalDate through, LocalDate suggestedFrom, LocalDate suggestedThrough,
                            String indexAnnualRate, String indexResidual, String deltaPercentagePoints,
                            List<BenchmarkPoint> points, Xirr portfolio) {}

    private record PreparedXirr(Xirr xirr, BigDecimal startValueRub, List<McftrBenchmarkModel.ExternalFlow> flows) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Xirr xirr(long owner, UUID account, LocalDate from, LocalDate end, String mode) {
        return prepareXirr(owner, account, from, end, mode, false).xirr();
    }

    public Xirr xirr(long owner, UUID account, LocalDate from, LocalDate end, String mode, boolean forceRefresh) {
        return Objects.requireNonNull(readTx.execute(status -> prepareXirr(owner, account, from, end, mode, forceRefresh))).xirr();
    }

    public Benchmark benchmark(long owner, UUID account, LocalDate from, LocalDate through) {
        return benchmark(owner, account, from, through, false);
    }

    public Benchmark benchmark(long owner, UUID account, LocalDate from, LocalDate through, boolean forceRefresh) {
        PreparedXirr prepared = Objects.requireNonNull(
                readTx.execute(status -> prepareXirr(owner, account, from, through, "confirmed", forceRefresh)));
        var history = forceRefresh ? market.mcftrHistory(from, through, true) : market.mcftrHistory(from, through);
        var simulated = McftrBenchmarkModel.evaluate(
                from, through, prepared.startValueRub(), history, prepared.flows(), prepared.xirr());
        boolean available = "available".equals(simulated.status());
        return new Benchmark(
                simulated.status(),
                simulated.reason(),
                McftrHistory.SERIES,
                "MOEX ISS · gross TR",
                McftrHistory.CURRENCY,
                "Matched cash flows · ACT/365F",
                from,
                through,
                simulated.suggestedFrom(),
                simulated.suggestedThrough(),
                available ? LedgerFinancials.decimal(simulated.annualRate()) : null,
                available ? LedgerFinancials.decimal(simulated.residual()) : null,
                available ? LedgerFinancials.decimal(simulated.deltaPercentagePoints()) : null,
                available ? simulated.points().stream()
                        .map(p -> new BenchmarkPoint(p.date(), LedgerFinancials.decimal(p.value()))).toList() : null,
                prepared.xirr());
    }

    private PreparedXirr prepareXirr(long owner, UUID account, LocalDate from, LocalDate end, String mode, boolean forceRefresh) {
        var facts = repository.facts(owner, account, end);
        if (!facts.scope().manual()) return new PreparedXirr(xirrResult(mode, from, end, "incomplete_history", null), null, List.of());
        boolean inception = "inception".equals(mode);
        var first = firstFact(facts);
        if (inception && (!from.equals(first) || facts.events().stream().anyMatch(e -> "OPENING".equals(e.kind())))) {
            return new PreparedXirr(xirrResult(mode, from, end, "unknown_start", null), null, List.of());
        }
        if (!inception && (first == null || from.isBefore(first))) {
            return new PreparedXirr(xirrResult(mode, from, end, "unconfirmed_start", null), null, List.of());
        }
        if (facts.money().stream().anyMatch(m -> !m.confirmed())) {
            return new PreparedXirr(xirrResult(mode, from, end, "incomplete_history", null), null, List.of());
        }
        var boundaries = inception ? List.of(end) : List.of(from, end);
        var cachedBoundaries = forceRefresh || repository.loadHistoryCache(owner, account, from, end).stateRevision() == 0L
                ? Map.<LocalDate, CachedSlice>of()
                : repository.cachedSlices(facts.scope().ledger(), boundaries);
        var values = new LinkedHashMap<LocalDate, Value>();
        var uncachedBoundaries = new ArrayList<LocalDate>();
        for (var b : boundaries) {
            var s = cachedBoundaries.get(b);
            if (s != null && !needsMarketRecheck(s)) {
                values.put(b, new Value(s.totalRub(), s.securitiesRub(), s.reason()));
            } else {
                uncachedBoundaries.add(b);
            }
        }
        var fx = rates(facts, boundaries, null);
        if (!uncachedBoundaries.isEmpty()) {
            var calculated = valuation.calculate(facts, uncachedBoundaries, fx, forceRefresh).values();
            values.putAll(calculated);
        }
        var coefficients = new HashMap<LocalDate, BigDecimal>();
        BigDecimal start = null;
        if (!inception) {
            start = values.get(from).total();
            if (start == null) return new PreparedXirr(xirrResult(mode, from, end, "unconfirmed_start", null), null, List.of());
            coefficients.put(from, start.negate());
        }
        var terminal = values.get(end).total();
        if (terminal == null) return new PreparedXirr(xirrResult(mode, from, end, "unconfirmed_end", null), start, List.of());
        coefficients.merge(end, terminal, BigDecimal::add);
        var externalFlows = new ArrayList<McftrBenchmarkModel.ExternalFlow>();
        for (var m : facts.money()) {
            if (!m.component().equals("CASH") || !(m.kind().equals("DEPOSIT") || m.kind().equals("WITHDRAWAL"))
                    || m.day().isBefore(from) || !inception && m.day().equals(from)) continue;
            var cash = LedgerFinancials.amount(m, Currency.RUB, fx);
            if (cash == null) return new PreparedXirr(xirrResult(mode, from, end, "missing_flow_fx", null), start, List.of());
            coefficients.merge(m.day(), cash.negate(), BigDecimal::add);
            if (cash.signum() != 0) externalFlows.add(new McftrBenchmarkModel.ExternalFlow(m.day(), null, cash));
        }
        var root = XirrCalculator.solve(from, coefficients);
        return new PreparedXirr(xirrResult(mode, from, end, root.reason(), root), start, List.copyOf(externalFlows));
    }

    public record HistoryPoint(LocalDate date, String value, String reason) {}
    public record History(String currency, String zone, List<HistoryPoint> points,
                          int closeRequests, int positionEventsReplayed, int cashEventsReplayed) {}

    public History history(long owner, UUID account, LocalDate from, LocalDate through) {
        return history(owner, account, from, through, false);
    }

    private record HistoryPlan(
            HistoryCacheRead cache,
            Set<LocalDate> missingDays,
            LocalDate checkpointDay,
            CheckpointState checkpointState,
            Facts deltaFacts,
            List<LocalDate> walkDays
    ) {}

    public History history(long owner, UUID account, LocalDate from, LocalDate through, boolean forceRefresh) {
        HistoryPlan plan = Objects.requireNonNull(readTx.execute(status -> {
            var cache = repository.loadHistoryCache(owner, account, from, through);
            var days = from.datesUntil(through.plusDays(1)).toList();
            if (!forceRefresh) {
                var need = new HashSet<LocalDate>();
                for (var d : days) {
                    var slice = cache.slicesInRange().get(d);
                    if (slice == null || needsMarketRecheck(slice)) need.add(d);
                }
                if (need.isEmpty()) {
                    return new HistoryPlan(cache, Set.of(), null, null, null, List.of());
                }
                var firstMissing = need.stream().min(LocalDate::compareTo).orElseThrow();
                CachedSlice checkpoint = null;
                for (var s : cache.slicesInRange().values()) {
                    if (s.valuationDate().isBefore(firstMissing) && s.stateJson() != null) checkpoint = s;
                }
                if (checkpoint == null && cache.checkpointBefore() != null
                        && cache.checkpointBefore().valuationDate().isBefore(firstMissing)) {
                    checkpoint = cache.checkpointBefore();
                }
                CheckpointState state = deserializeState(checkpoint == null ? null : checkpoint.stateJson());
                LocalDate cpDay = state == null || checkpoint == null ? null : checkpoint.valuationDate();
                Set<Long> activeIds = state == null ? Set.of() : state.holdings().keySet();
                var facts = repository.factsAfter(cache.scope(), cpDay, through, activeIds);
                LocalDate walkStart = cpDay == null ? from : cpDay.plusDays(1);
                var walkDays = walkStart.datesUntil(through.plusDays(1)).toList();
                return new HistoryPlan(cache, Set.copyOf(need), cpDay, state, facts, walkDays);
            }
            var facts = repository.factsAfter(cache.scope(), null, through, Set.of());
            return new HistoryPlan(cache, Set.copyOf(days), null, null, facts, days);
        }));

        if (plan.missingDays().isEmpty()) {
            var points = from.datesUntil(through.plusDays(1)).map(day -> {
                var slice = plan.cache().slicesInRange().get(day);
                return new HistoryPoint(day, LedgerFinancials.decimal(slice.totalRub()), slice.reason());
            }).toList();
            return new History("RUB", "Europe/Moscow", points, 0, 0, 0);
        }

        var firstFact = plan.cache().firstFactDay();
        var priceDays = new HashSet<LocalDate>();
        for (var d : plan.walkDays()) {
            if (!plan.cache().scope().manual() || (firstFact != null && !d.isBefore(firstFact))) {
                if (plan.missingDays().contains(d)) priceDays.add(d);
            }
        }
        var fx = rates(plan.deltaFacts(), List.copyOf(priceDays), plan.checkpointState());
        var result = valuation.calculateIncremental(
                plan.deltaFacts(), plan.checkpointDay(), plan.checkpointState(),
                plan.walkDays(), priceDays, fx, forceRefresh);

        var toSave = new ArrayList<CachedSlice>();
        var computedValues = new HashMap<LocalDate, Value>();
        for (var d : plan.walkDays()) {
            var calc = result.days().get(d);
            boolean beforeHistory = plan.cache().scope().manual() && (firstFact == null || d.isBefore(firstFact));
            Value v = beforeHistory ? Value.gap("before_history")
                    : (calc != null && calc.value() != null ? calc.value() : null);
            String stateJson = beforeHistory ? serializeState(emptyState())
                    : (calc != null && calc.stateAfter() != null ? serializeState(calc.stateAfter()) : null);
            if (v != null) {
                computedValues.put(d, v);
                toSave.add(new CachedSlice(d, plan.cache().stateRevision(), v.total(), v.securities(), v.reason(), stateJson));
            } else if (!plan.cache().slicesInRange().containsKey(d) && stateJson != null) {
                toSave.add(new CachedSlice(d, plan.cache().stateRevision(), null, null, null, stateJson));
            }
        }

        if (!toSave.isEmpty()) {
            writeTx.executeWithoutResult(status -> repository.saveSlicesIfRevisionMatches(
                    plan.cache().scope().ledger(), plan.cache().stateRevision(), plan.cache().factSignature(), toSave));
        }

        var points = from.datesUntil(through.plusDays(1)).map(day -> {
            var updated = computedValues.get(day);
            if (updated != null) {
                return new HistoryPoint(day, LedgerFinancials.decimal(updated.total()), updated.reason());
            }
            var cached = plan.cache().slicesInRange().get(day);
            if (cached != null) {
                return new HistoryPoint(day, LedgerFinancials.decimal(cached.totalRub()), cached.reason());
            }
            return new HistoryPoint(day, null, "before_history");
        }).toList();

        return new History("RUB", "Europe/Moscow", points,
                result.marketRequests(), result.positionEventsReplayed(), result.cashEventsReplayed());
    }

    public void recheckHistory(long owner, UUID account) {
        writeTx.executeWithoutResult(status -> repository.invalidateAll(owner, account));
    }

    private boolean needsMarketRecheck(CachedSlice slice) {
        return market.isConfigured() && ("missing_close".equals(slice.reason()) || "missing_fx".equals(slice.reason()));
    }

    private CheckpointState deserializeState(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return json.readValue(raw, CheckpointState.class);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private String serializeState(CheckpointState state) {
        if (state == null) return null;
        return json.writeValueAsString(state);
    }

    private static CheckpointState emptyState() {
        return new CheckpointState(Map.of(), Map.of(), null, false, false, false, List.of());
    }

    private static LocalDate firstFact(Facts facts) {
        return java.util.stream.Stream.concat(facts.events().stream().map(Event::day),
                        facts.money().stream().filter(Money::confirmed).map(Money::day))
                .min(LocalDate::compareTo).orElse(null);
    }

    private static Xirr xirrResult(String mode, LocalDate from, LocalDate end, String reason, XirrCalculator.Root root) {
        return new Xirr(reason == null ? "confirmed" : "unavailable", reason, mode, from, end, "RUB", "ACT/365F",
                root == null ? null : LedgerFinancials.decimal(root.rate()), root == null ? null : LedgerFinancials.decimal(root.residual()));
    }

    private ExchangeRateProvider.Book rates(Facts facts, List<LocalDate> extra, CheckpointState initial) {
        var dates = new HashSet<>(extra);
        var currencies = new HashSet<Currency>();
        if (!extra.isEmpty()) {
            facts.instruments().forEach(i -> {
                var c = Currency.fromCode(i.currency());
                if (c != null && c != Currency.RUB) currencies.add(c);
            });
            if (initial != null) {
                initial.balances().keySet().forEach(code -> {
                    var c = Currency.fromCode(code);
                    if (c != null && c != Currency.RUB) currencies.add(c);
                });
                initial.holdings().values().forEach(h -> {
                    var c = Currency.fromCode(h.nominalCurrency());
                    if (c != null && c != Currency.RUB) currencies.add(c);
                });
            }
        }
        facts.money().stream().filter(Money::confirmed).forEach(m -> {
            var c = Currency.fromCode(m.currency());
            if (c != null && c != Currency.RUB) { dates.add(m.day()); currencies.add(c); }
        });
        facts.events().forEach(e -> {
            var c = e.openingCurrency() == null ? null : Currency.fromCode(e.openingCurrency());
            if (c != null && c != Currency.RUB) { dates.add(e.day()); currencies.add(c); }
            var nc = e.nominalCurrency() == null ? null : Currency.fromCode(e.nominalCurrency());
            if (nc != null && nc != Currency.RUB) { dates.add(e.day()); currencies.add(nc); }
        });
        return exchangeRates.load(dates, currencies, Currency.RUB);
    }
}
