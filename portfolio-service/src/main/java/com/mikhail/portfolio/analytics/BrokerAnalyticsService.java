package com.mikhail.portfolio.analytics;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.domain.Currency;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.mikhail.portfolio.analytics.BrokerAnalyticsModel.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;


/**
 * Аналитика выбранного брокерского источника: текущее состояние, потоки, выплаты, расходы, результат,
 * исторические ряды, XIRR и сравнение с MCFTR. Источник только для чтения; журнал не затрагивается.
 */
@Service
public class BrokerAnalyticsService {
    private static final String PRICE_CONVENTION = "last_confirmed_close";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final BrokerConnections connections;
    private final MarketDataClient market;
    private final ExchangeRateProvider exchangeRates;
    private final BrokerValuation valuation;
    private final Clock clock;

    @Autowired
    public BrokerAnalyticsService(@Autowired(required = false) BrokerConnections connections,
                                  MarketDataClient market, ExchangeRateProvider exchangeRates) {
        this(connections, market, exchangeRates, Clock.system(BrokerAnalyticsComputation.MOSCOW));
    }

    BrokerAnalyticsService(BrokerConnections connections, MarketDataClient market,
                           ExchangeRateProvider exchangeRates, Clock clock) {
        this.connections = connections;
        this.market = market;
        this.exchangeRates = exchangeRates;
        this.valuation = new BrokerValuation(market);
        this.clock = clock;
    }

    private record BenchmarkWindow(BrokerAnalyticsComputation.Range range, BrokerValuation.Value start,
                                   List<BrokerAnalyticsComputation.Flow> flows) {}

    public Analytics analytics(long owner, UUID account, String period) {
        var today = LocalDate.now(clock);
        if (connections == null) return unavailable("broker_connection_unavailable", period, today, null);
        // Оба чтения и рыночные запросы относятся к одному выбранному источнику и поколению авторизации.
        UUID selection = connections.sourceSelection(owner, account);
        String epoch = connections.sourceEpoch(owner, account);
        if (epoch != null && selection == null) return unavailable("source_unavailable", period, today, null);

        BrokerPortfolio snapshot = null;
        String snapshotReason = null;
        try {
            snapshot = connections.currentPortfolio(owner, account);
            if (snapshot == null) snapshotReason = "broker_snapshot_unavailable";
        } catch (RuntimeException failure) {
            // Сбой снимка не отменяет независимую историю: доступ перепроверяется ниже.
            snapshotReason = "broker_snapshot_unavailable";
        }
        var data = connections.sourceData(owner, account);
        if (data == null) return unavailable("source_unavailable", period, today, snapshotReason);

        var reasons = new LinkedHashSet<String>();
        var ops = BrokerSourceFacts.executed(data.facts(), reasons, BrokerAnalyticsComputation.MOSCOW);
        var firstDay = ops.isEmpty() ? null : ops.getFirst().day();
        var range = BrokerAnalyticsComputation.range(period, today, firstDay);
        var book = loadFx(ops);
        BrokerSourceFacts.RubConverter fx = (amount, currency, day) -> toRub(book, amount, currency, day);

        // Первое сохранённое пополнение само по себе не доказывает пустой счёт: нужно, чтобы
        // сегодняшний снимок полностью объяснялся воспроизведённой историей (бумаги и деньги).
        String historyReason = ops.isEmpty() ? "no_history"
                : !BrokerSourceFacts.DEPOSIT.equals(ops.getFirst().type()) ? "unconfirmed_start" : null;
        List<BrokerSourceFacts.DayState> states = List.of();
        if (historyReason == null) {
            states = BrokerSourceFacts.replay(ops, firstDay, today, fx);
            if (!openingConfirmed(ops, snapshot, states)) {
                historyReason = "unconfirmed_start";
                states = List.of();
            }
        }
        if (historyReason != null) reasons.add(historyReason);

        var series = !states.isEmpty()
                ? valuation.loadSeries(traded(ops), firstDay, today) : Map.<String, BrokerValuation.Series>of();
        var values = new LinkedHashMap<LocalDate, BrokerValuation.Value>();
        for (var state : states) values.put(state.day(), valuation.value(state, series, fx));

        var aggregates = BrokerAnalyticsComputation.aggregate(ops, range, fx, reasons);
        var flowProblem = aggregates.externalProblem();
        var start = BrokerAnalyticsComputation.startValue(range, firstDay, values, historyReason);
        var end = BrokerAnalyticsComputation.endValue(snapshot, values, today);
        var result = BrokerAnalyticsComputation.result(range, aggregates, start, end, historyReason, values, today, firstDay);
        var points = BrokerAnalyticsComputation.points(range, aggregates, values, start, end, today, historyReason);
        var xirr = BrokerAnalyticsComputation.xirr(range, aggregates.external(), start, end, historyReason, flowProblem);
        // Модель MCFTR требует положительное открытие: при старте с нуля интервал сравнения сдвигается
        // на первую подтверждённую сессию, и фактический интервал возвращается в DTO.
        // MCFTR close подтверждается только за завершённые сессии: сравнение идёт по последний день строго
        // до сегодня, с той же оценкой портфеля на эту дату и теми же внешними потоками.
        var window = benchmarkWindow(range, values, start, aggregates.external(), today);
        var windowEnd = window.range().to().equals(range.to()) ? end : values.get(window.range().to());
        var benchmarkXirr = BrokerAnalyticsComputation.xirr(window.range(), window.flows(), window.start(), windowEnd,
                historyReason, flowProblem);
        var benchmark = BrokerAnalyticsComputation.benchmark(market, window.range(), window.flows(), window.start(),
                windowEnd, benchmarkXirr, historyReason, flowProblem);
        if (!sourceStillSelected(owner, account, selection, epoch)) {
            return unavailable("source_unavailable", period, today, "source_unavailable");
        }

        var structure = structure(snapshot);
        var classes = classes(snapshot);
        String status = snapshot != null && result.reason() == null ? "available" : "partial";
        return new Analytics(status, List.copyOf(reasons), "RUB", "Europe/Moscow", range.key(),
                range.from(), range.to(), PRICE_CONVENTION,
                data.synchronizedAt() == null ? null : data.synchronizedAt().toString(),
                current(snapshot, snapshotReason), aggregates.flows(), aggregates.payouts(), aggregates.expenses(),
                result, points.value(), points.invested(), points.profit(), structure.items(), classes.items(),
                structure.base(), classes.base(), aggregates.monthly(), xirr, benchmark, snapshot);
    }

    /** Подтверждение нулевого старта: последний воспроизведённый остаток совпадает со снимком брокера. */
    private static boolean openingConfirmed(List<BrokerSourceFacts.Op> ops, BrokerPortfolio snapshot,
                                            List<BrokerSourceFacts.DayState> states) {
        if (ops.isEmpty() || !BrokerSourceFacts.DEPOSIT.equals(ops.getFirst().type())) return false;
        if (states.isEmpty()) return false;
        // Без снимка история остаётся независимой; при наличии снимка она обязана с ним сходиться.
        if (snapshot == null) return true;
        if (snapshot.partial()) return false;
        var last = states.getLast();
        var snapshotCash = BrokerAnalyticsComputation.decimal(snapshot.cashRub());
        if (snapshotCash == null || last.cashRub() == null || snapshotCash.compareTo(last.cashRub()) != 0) return false;
        var replayed = new TreeMap<String, BigDecimal>();
        for (var entry : last.positions().entrySet()) {
            if (entry.getValue().signum() != 0) replayed.put(entry.getKey(), entry.getValue());
        }
        var actual = new TreeMap<String, BigDecimal>();
        for (var position : snapshot.positions()) {
            if ("currency".equals(position.instrumentType())) continue;
            var quantity = BrokerAnalyticsComputation.decimal(position.quantity());
            if (quantity == null) return false;
            if (quantity.signum() != 0) {
                var key = position.instrumentId() != null ? position.instrumentId() : position.ticker();
                if (key == null) return false;
                actual.merge(key, quantity, BigDecimal::add);
            }
        }
        if (!replayed.keySet().equals(actual.keySet())) return false;
        for (var key : replayed.keySet()) {
            if (replayed.get(key).compareTo(actual.get(key)) != 0) return false;
        }
        return true;
    }

    /** После сетевых вызовов доступ и выбранный источник/поколение должны остаться прежними. */
    private boolean sourceStillSelected(long owner, UUID account, UUID selection, String epoch) {
        if (epoch != null) {
            if (selection == null) return false;
            var afterEpoch = connections.sourceEpoch(owner, account);
            if (!epoch.equals(afterEpoch)) return false;
            return selection.equals(connections.sourceSelection(owner, account));
        }
        if (selection != null && !selection.equals(connections.sourceSelection(owner, account))) return false;
        // Старые/упрощённые подключения без epoch: повторное чтение источника проверяет доступ и поколение.
        return connections.sourceData(owner, account) != null;
    }

    private BenchmarkWindow benchmarkWindow(BrokerAnalyticsComputation.Range range,
                                           Map<LocalDate, BrokerValuation.Value> values,
                                           BrokerValuation.Value start,
                                           List<BrokerAnalyticsComputation.Flow> flows,
                                           LocalDate today) {
        LocalDate through = range.to().isBefore(today) ? range.to() : today.minusDays(1);
        if (!range.from().isBefore(through)) {
            return new BenchmarkWindow(new BrokerAnalyticsComputation.Range(range.key(), range.from(), through),
                    start, List.of());
        }
        if (start != null && start.total() != null && start.total().signum() > 0) {
            return new BenchmarkWindow(new BrokerAnalyticsComputation.Range(range.key(), range.from(), through),
                    start, flows.stream().filter(flow -> !flow.day().isAfter(through)).toList());
        }
        for (var entry : values.entrySet()) {
            var day = entry.getKey();
            var value = entry.getValue();
            if (value == null || value.total() == null || value.total().signum() <= 0) continue;
            if (!McftrBenchmarkModel.MOEX_MCFTR_CALENDAR.isExpectedSession(day)) continue;
            if (!day.isBefore(through)) break;
            return new BenchmarkWindow(new BrokerAnalyticsComputation.Range(range.key(), day, through), value,
                    flows.stream().filter(flow -> flow.day().isAfter(day) && !flow.day().isAfter(through)).toList());
        }
        return new BenchmarkWindow(new BrokerAnalyticsComputation.Range(range.key(), range.from(), through), start,
                flows.stream().filter(flow -> !flow.day().isAfter(through)).toList());
    }

    private record Row(String ticker, String name, String assetClass, BigDecimal value) {}

    private record StructureView(List<StructureItem> items, String base) {}

    private record ClassesView(List<ClassItem> items, String base) {}

    private static Current current(BrokerPortfolio snapshot, String reason) {
        if (snapshot == null) {
            return new Current("unavailable", reason == null ? "broker_snapshot_unavailable" : reason, null,
                    null, null, null, null, null, null, false, List.of());
        }
        var holdings = new ArrayList<Holding>();
        for (var position : snapshot.positions()) {
            if ("currency".equals(position.instrumentType())) continue;
            holdings.add(new Holding(position.ticker() == null ? position.instrumentId() : position.ticker(),
                    position.instrumentName(), assetClass(position.instrumentType()), position.quantity(),
                    position.unitPriceRub(), position.valueRub(),
                    position.valueRub() == null ? "broker_valuation_unavailable" : null));
        }
        return new Current("available", null, snapshot.receivedAt(), snapshot.totalRub(), securities(snapshot),
                snapshot.sharesRub(), snapshot.bondsRub(), snapshot.fundsRub(), snapshot.cashRub(),
                snapshot.partial(), List.copyOf(holdings));
    }

    private static String securities(BrokerPortfolio snapshot) {
        var shares = BrokerAnalyticsComputation.decimal(snapshot.sharesRub());
        var bonds = BrokerAnalyticsComputation.decimal(snapshot.bondsRub());
        var funds = BrokerAnalyticsComputation.decimal(snapshot.fundsRub());
        if (shares == null || bonds == null || funds == null) return null;
        return BrokerAnalyticsComputation.text(shares.add(bonds).add(funds));
    }

    /** Структура по бумагам: база процентов — сумма подтверждённых оценок бумаг, без денег. */
    private static StructureView structure(BrokerPortfolio snapshot) {
        if (snapshot == null) return new StructureView(List.of(), null);
        var rows = new ArrayList<Row>();
        BigDecimal total = BigDecimal.ZERO;
        boolean complete = true;
        for (var position : snapshot.positions()) {
            if ("currency".equals(position.instrumentType())) continue;
            var value = BrokerAnalyticsComputation.decimal(position.valueRub());
            if (value == null) complete = false;
            else total = total.add(value);
            rows.add(new Row(position.ticker() == null ? position.instrumentId() : position.ticker(),
                    position.instrumentName(), assetClass(position.instrumentType()), value));
        }
        rows.sort(Comparator.comparing(Row::value, Comparator.nullsLast(Comparator.reverseOrder())));
        if (!complete || total.signum() <= 0) {
            return new StructureView(rows.stream()
                    .map(row -> new StructureItem(row.ticker(), row.name(), row.assetClass(),
                            row.value() == null ? null : BrokerAnalyticsComputation.text(row.value()), null))
                    .toList(), null);
        }
        var base = total;
        return new StructureView(rows.stream()
                .map(row -> new StructureItem(row.ticker(), row.name(), row.assetClass(),
                        BrokerAnalyticsComputation.text(row.value()),
                        BrokerAnalyticsComputation.text(row.value().multiply(HUNDRED).divide(base, 2, RoundingMode.HALF_EVEN))))
                .toList(), BrokerAnalyticsComputation.text(base));
    }

    /** Классы с фондами и деньгами: база процентов — официальный итог счёта, а не сумма известных частей. */
    private static ClassesView classes(BrokerPortfolio snapshot) {
        if (snapshot == null) return new ClassesView(List.of(), null);
        var base = BrokerAnalyticsComputation.decimal(snapshot.totalRub());
        var items = List.of(
                classItem("EQUITY", snapshot.sharesRub(), base),
                classItem("BOND", snapshot.bondsRub(), base),
                classItem("FUND", snapshot.fundsRub(), base),
                classItem("CASH", snapshot.cashRub(), base));
        return new ClassesView(items, base == null ? null : BrokerAnalyticsComputation.text(base));
    }

    private static ClassItem classItem(String assetClass, String amount, BigDecimal base) {
        var value = BrokerAnalyticsComputation.decimal(amount);
        String percent = null;
        String reason = null;
        if (value == null) reason = "broker_valuation_unavailable";
        else if (base == null || base.signum() <= 0) reason = "broker_total_unavailable";
        else percent = BrokerAnalyticsComputation.text(value.multiply(HUNDRED).divide(base, 2, RoundingMode.HALF_EVEN));
        return new ClassItem(assetClass, value == null ? null : BrokerAnalyticsComputation.text(value), percent, reason);
    }

    private static String assetClass(String instrumentType) {
        if ("share".equals(instrumentType)) return "EQUITY";
        if ("bond".equals(instrumentType)) return "BOND";
        if ("etf".equals(instrumentType)) return "FUND";
        return "UNKNOWN";
    }

    private static List<BrokerSourceFacts.Op> traded(List<BrokerSourceFacts.Op> ops) {
        var unique = new LinkedHashMap<String, BrokerSourceFacts.Op>();
        for (var op : ops) {
            if (op.key() == null || op.quantity() == null) continue;
            if (!BrokerSourceFacts.BUY.equals(op.type()) && !BrokerSourceFacts.SELL.equals(op.type())) continue;
            var existing = unique.get(op.key());
            if (existing == null || (existing.ticker() == null && op.ticker() != null)) unique.put(op.key(), op);
        }
        return List.copyOf(unique.values());
    }

    private ExchangeRateProvider.Book loadFx(List<BrokerSourceFacts.Op> ops) {
        var currencies = new LinkedHashSet<Currency>();
        var dates = new LinkedHashSet<LocalDate>();
        for (var op : ops) {
            dates.add(op.day());
            addCurrency(currencies, op.paymentCurrency());
            addCurrency(currencies, op.commissionCurrency());
        }
        if (currencies.isEmpty()) return null;
        try {
            return exchangeRates.load(dates, currencies, Currency.RUB);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static void addCurrency(Set<Currency> target, String code) {
        if (code == null || "RUB".equalsIgnoreCase(code)) return;
        var currency = Currency.fromCode(code.toUpperCase(Locale.ROOT));
        if (currency != null && currency != Currency.RUB) target.add(currency);
    }

    private static BigDecimal toRub(ExchangeRateProvider.Book book, BigDecimal amount, String currency, LocalDate day) {
        if (amount == null || currency == null) return null;
        if ("RUB".equalsIgnoreCase(currency)) return amount;
        var from = Currency.fromCode(currency.toUpperCase(Locale.ROOT));
        if (from == null || book == null) return null;
        return book.convert(amount, from, Currency.RUB, day);
    }

    private static Analytics unavailable(String reason, String period, LocalDate today, String snapshotReason) {
        var range = BrokerAnalyticsComputation.range(period, today, null);
        return new Analytics("unavailable", List.of(reason), "RUB", "Europe/Moscow", range.key(), range.from(),
                range.to(), PRICE_CONVENTION, null,
                new Current("unavailable", snapshotReason == null ? reason : snapshotReason, null, null, null, null,
                        null, null, null, false, List.of()),
                new Flows(null, 0, null, 0, null, null, null),
                new Payouts(null, 0, null, 0),
                new Expenses(null, 0, null, 0),
                new Result(null, null, BrokerAnalyticsComputation.RESULT_METHOD, null, null, null, null, null, reason),
                List.of(), List.of(), List.of(), List.of(), List.of(), null, null, List.of(),
                new LedgerAnalyticsService.Xirr("unavailable", reason, "period", range.from(), range.to(), "RUB",
                        "ACT/365F", null, null),
                BrokerAnalyticsComputation.unavailableBenchmark(reason, range, null), null);
    }
}