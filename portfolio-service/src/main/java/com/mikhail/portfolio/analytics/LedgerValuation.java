package com.mikhail.portfolio.analytics;

import com.mikhail.common.domain.AssetClass;
import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.*;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class LedgerValuation {
    private final MarketDataClient market;
    LedgerValuation(MarketDataClient market) { this.market = market; }

    record Value(BigDecimal total, BigDecimal securities, String reason) {
        static Value gap(String reason) { return new Value(null,null,reason); }
    }
    record Series(Map<LocalDate,Value> values, int marketRequests, int positionEventsReplayed, int cashEventsReplayed) {}
    public record Holding(BigDecimal quantity, BigDecimal nominal, String nominalCurrency) {}
    public record HoldingBreakdown(Long instrumentId, String ticker, String isin, String tradingCurrency,
                                   BigDecimal quantity, BigDecimal nominal, String nominalCurrency,
                                   AssetClass assetClass, BigDecimal valueRub, MarketDataCandle candle,
                                   String issueReason, String sourceInstrumentId, String instrumentName) {
        public HoldingBreakdown(Long instrumentId, String ticker, String isin, String tradingCurrency,
                                BigDecimal quantity, BigDecimal nominal, String nominalCurrency,
                                AssetClass assetClass, BigDecimal valueRub, MarketDataCandle candle, String issueReason) {
            this(instrumentId, ticker, isin, tradingCurrency, quantity, nominal, nominalCurrency,
                    assetClass, valueRub, candle, issueReason, null, null);
        }
    }
    public record DayBreakdown(String gapReason, BigDecimal freeCashRub, Map<String, BigDecimal> cashByCurrency,
                               List<HoldingBreakdown> holdings, boolean marketDataUnavailable) {}
    record CheckpointState(Map<String, BigDecimal> balances, Map<Long, Holding> holdings,
                           LocalDate latestOpening, boolean badQuantity, boolean disputed,
                           boolean undated, List<LocalDate> pendingEnds) {}
    record CalculatedDay(LocalDate day, Value value, CheckpointState stateAfter) {}
    record IncrementalResult(Map<LocalDate, CalculatedDay> days, int marketRequests,
                             int positionEventsReplayed, int cashEventsReplayed) {}

    private record Slice(Map<String,BigDecimal> cash, Map<Long,Holding> holdings, String reason) {}
    private record Range(LocalDate from,LocalDate through) {}
    private record ReplayResult(Map<Long, Instrument> instrumentsById, Map<LocalDate, Slice> slices,
                                Map<LocalDate, CheckpointState> statesAfter, Map<Long, Map<LocalDate, MarketDataCandle>> closes,
                                Set<Long> unavailableInstruments, int marketRequests,
                                int positionEventsReplayed, int cashEventsReplayed) {}

    Series calculate(Facts facts, List<LocalDate> ordered, ExchangeRateProvider.Book fx) {
        return calculate(facts, ordered, fx, false);
    }

    Series calculate(Facts facts, List<LocalDate> ordered, ExchangeRateProvider.Book fx, boolean forceRefresh) {
        var inc = calculateIncremental(facts, null, null, ordered, Set.copyOf(ordered), fx, forceRefresh);
        var values = new LinkedHashMap<LocalDate, Value>();
        inc.days().forEach((day, calc) -> values.put(day, calc.value()));
        return new Series(values, inc.marketRequests(), inc.positionEventsReplayed(), inc.cashEventsReplayed());
    }

    /**
     * Однодневная расшифровка позиций и свободного остатка для оценки ребалансировки.
     * Для не-manual счёта вызывается только после подтверждённой сверки импорта брокера.
     */
    public DayBreakdown evaluateDay(Facts facts, LocalDate day, ExchangeRateProvider.Book fx, boolean allowNonManual) {
        if (!allowNonManual && !facts.scope().manual()) {
            return new DayBreakdown("incomplete_history", null, Map.of(), List.of(), false);
        }
        var replay = replayAndLoad(facts, null, null, List.of(day), Set.of(day), allowNonManual, false);
        var slice = replay.slices().get(day);
        if (slice == null || slice.reason() != null) {
            return new DayBreakdown(slice == null ? "incomplete_history" : slice.reason(), null, Map.of(), List.of(), false);
        }
        var cashByCurrency = Map.copyOf(slice.cash());
        BigDecimal freeCashRub = BigDecimal.ZERO;
        boolean cashFxMissing = false;
        for (var balance : slice.cash().entrySet()) {
            var converted = LedgerFinancials.convert(balance.getValue(), balance.getKey(), day, Currency.RUB, fx);
            if (converted == null) {
                cashFxMissing = true;
                freeCashRub = null;
                break;
            }
            freeCashRub = freeCashRub.add(converted);
        }

        if (slice.holdings().isEmpty()) {
            if (cashFxMissing) {
                return new DayBreakdown("missing_fx", null, cashByCurrency, List.of(), false);
            }
            if (freeCashRub.signum() > 0) {
                return new DayBreakdown("no_securities", freeCashRub, cashByCurrency, List.of(), false);
            }
            return new DayBreakdown("empty_portfolio", BigDecimal.ZERO, cashByCurrency, List.of(), false);
        }

        var holdings = new ArrayList<HoldingBreakdown>(slice.holdings().size());
        String holdingGap = null;
        int gapPriority = Integer.MAX_VALUE;
        for (var entry : slice.holdings().entrySet()) {
            long id = entry.getKey();
            var holding = entry.getValue();
            var instrument = replay.instrumentsById().get(id);
            var ticker = instrument == null ? "#" + id : instrument.ticker();
            var isin = instrument == null ? null : instrument.isin();
            var currency = instrument == null ? null : instrument.currency();
            var candle = replay.closes().getOrDefault(id, Map.of()).get(day);

            AssetClass assetClass = holding.nominal() != null ? AssetClass.BOND : AssetClass.UNKNOWN;
            BigDecimal valueRub = null;
            String issueReason = null;

            if (candle == null) {
                issueReason = replay.unavailableInstruments().contains(id) ? "market_data_unavailable" : "missing_close";
            } else if (holding.nominal() != null) {
                assetClass = AssetClass.BOND;
                var bond = candle.bondPrice();
                if (!candle.instrument().isBond() || bond == null
                        || bond.nominal().compareTo(holding.nominal()) != 0
                        || !candle.currency().equals(holding.nominalCurrency())) {
                    issueReason = "bond_nominal_mismatch";
                } else {
                    var price = holding.nominal().multiply(bond.cleanPercent()).movePointLeft(2).add(bond.accruedInterest());
                    valueRub = LedgerFinancials.convert(price.multiply(holding.quantity()), candle.currency(), day, Currency.RUB, fx);
                    if (valueRub == null) issueReason = "missing_fx";
                }
            } else if (candle.instrument().isBond()) {
                assetClass = AssetClass.BOND;
                issueReason = "bond_nominal_mismatch";
            } else if ("share".equals(candle.instrument().kind())) {
                assetClass = AssetClass.EQUITY;
                var price = candle.close();
                if (price == null) {
                    issueReason = "missing_close";
                } else {
                    valueRub = LedgerFinancials.convert(price.multiply(holding.quantity()), candle.currency(), day, Currency.RUB, fx);
                    if (valueRub == null) issueReason = "missing_fx";
                }
            } else {
                assetClass = AssetClass.UNKNOWN;
                issueReason = "unknown_asset_class";
            }

            if (issueReason != null) {
                int p = gapPriority(issueReason);
                if (p < gapPriority) {
                    gapPriority = p;
                    holdingGap = issueReason;
                }
            }
            holdings.add(new HoldingBreakdown(id, ticker, isin, currency, holding.quantity(),
                    holding.nominal(), holding.nominalCurrency(), assetClass, valueRub, candle, issueReason, null,
                    instrument == null ? null : instrument.name()));
        }

        String finalGap = holdingGap != null ? holdingGap : (cashFxMissing ? "missing_fx" : null);
        return new DayBreakdown(finalGap, freeCashRub, cashByCurrency, List.copyOf(holdings),
                !replay.unavailableInstruments().isEmpty());
    }

    private static int gapPriority(String reason) {
        return switch (reason) {
            case "bond_nominal_mismatch" -> 1;
            case "unknown_asset_class" -> 2;
            case "market_data_unavailable" -> 3;
            case "missing_close" -> 4;
            case "missing_fx" -> 5;
            default -> 6;
        };
    }

    IncrementalResult calculateIncremental(Facts facts, LocalDate checkpointDay, CheckpointState initial,
                                           List<LocalDate> ordered, Set<LocalDate> priceDays,
                                           ExchangeRateProvider.Book fx, boolean forceRefresh) {
        var out = new LinkedHashMap<LocalDate, CalculatedDay>();
        if (!facts.scope().manual()) {
            ordered.forEach(d -> out.put(d, new CalculatedDay(d, Value.gap("incomplete_history"), null)));
            return new IncrementalResult(out, 0, 0, 0);
        }
        var replay = replayAndLoad(facts, checkpointDay, initial, ordered, priceDays, false, forceRefresh);
        replay.slices().forEach((day, slice) -> {
            Value val = priceDays.contains(day) ? value(day, slice, replay.closes(), fx) : null;
            out.put(day, new CalculatedDay(day, val, replay.statesAfter().get(day)));
        });
        return new IncrementalResult(out, replay.marketRequests(), replay.positionEventsReplayed(), replay.cashEventsReplayed());
    }

    private ReplayResult replayAndLoad(Facts facts, LocalDate checkpointDay, CheckpointState initial,
                                       List<LocalDate> ordered, Set<LocalDate> priceDays,
                                       boolean allowNonManual, boolean forceRefresh) {
        var instrumentById = facts.instruments().stream().collect(Collectors.toMap(Instrument::id, Function.identity()));
        if (!allowNonManual && !facts.scope().manual()) {
            var slices = new LinkedHashMap<LocalDate, Slice>();
            ordered.forEach(d -> slices.put(d, new Slice(Map.of(), Map.of(), "incomplete_history")));
            return new ReplayResult(instrumentById, slices, Map.of(), Map.of(), Set.of(), 0, 0, 0);
        }
        var pendingStarts = new TreeMap<LocalDate, List<LocalDate>>();
        var activeDeadlines = new TreeMap<LocalDate, Integer>();
        if (initial != null && initial.pendingEnds() != null) {
            for (var end : initial.pendingEnds()) {
                if (end != null) activeDeadlines.merge(end, 1, Integer::sum);
            }
        }
        for (var event : facts.events()) {
            if (event.kind().equals("OPENING")) continue;
            var cashDay = event.cashDay();
            if (cashDay != null && cashDay.isBefore(event.day())) {
                if (checkpointDay == null || cashDay.isAfter(checkpointDay)) {
                    pendingStarts.computeIfAbsent(cashDay, ignored -> new ArrayList<>()).add(event.day());
                }
            } else if (cashDay == null || cashDay.isAfter(event.day())) {
                if (checkpointDay == null || event.day().isAfter(checkpointDay)) {
                    pendingStarts.computeIfAbsent(event.day(), ignored -> new ArrayList<>()).add(cashDay);
                }
            }
            var settlement = event.settlement();
            if (settlement != null && settlement.isAfter(event.day())) {
                if (checkpointDay == null || event.day().isAfter(checkpointDay)) {
                    pendingStarts.computeIfAbsent(event.day(), ignored -> new ArrayList<>()).add(settlement);
                }
            }
        }

        int openEndedPending = 0;
        var balances = new TreeMap<String, BigDecimal>();
        if (initial != null && initial.balances() != null) balances.putAll(initial.balances());
        var active = new TreeMap<Long, Holding>();
        if (initial != null && initial.holdings() != null) active.putAll(initial.holdings());
        var latestOpening = initial == null ? null : initial.latestOpening();
        for (var e : facts.events()) {
            if ("OPENING".equals(e.kind()) && (latestOpening == null || e.day().isAfter(latestOpening))) {
                latestOpening = e.day();
            }
        }
        boolean undated = (initial != null && initial.undated()) || facts.money().stream().anyMatch(Money::undated);
        boolean disputed = initial != null && initial.disputed();
        boolean badQuantity = initial != null && initial.badQuantity();

        int scans = 0;
        while (scans < facts.events().size() && checkpointDay != null && !facts.events().get(scans).day().isAfter(checkpointDay)) {
            scans++;
        }
        int moves = 0;
        while (moves < facts.money().size() && checkpointDay != null
                && facts.money().get(moves).day() != null && !facts.money().get(moves).day().isAfter(checkpointDay)) {
            moves++;
        }
        int posReplayed = 0;
        int cashReplayed = 0;

        var slices = new LinkedHashMap<LocalDate, Slice>();
        var statesAfter = new LinkedHashMap<LocalDate, CheckpointState>();
        var heldRange = new TreeMap<Long, Range>();

        for (var day : ordered) {
            var started = pendingStarts.headMap(day, true);
            if (!started.isEmpty()) {
                for (var ends : started.values()) {
                    for (var end : ends) {
                        if (end == null) openEndedPending++;
                        else if (end.isAfter(day)) activeDeadlines.merge(end, 1, Integer::sum);
                    }
                }
                started.clear();
            }
            activeDeadlines.headMap(day, true).clear();
            int pending = openEndedPending;
            for (int c : activeDeadlines.values()) pending += c;

            while (moves < facts.money().size()) {
                var money = facts.money().get(moves);
                if (money.day() == null || money.day().isAfter(day)) break;
                moves++;
                cashReplayed++;
                disputed |= money.disputed();
                if (money.cashEffect() && money.confirmed()) {
                    balances.merge(money.currency(), money.amount(), (a, b) -> {
                        var sum = a.add(b);
                        return sum.signum() == 0 ? null : sum;
                    });
                }
            }
            while (scans < facts.events().size() && !facts.events().get(scans).day().isAfter(day)) {
                var effectDay = facts.events().get(scans).day();
                var changed = new HashSet<Long>();
                do {
                    var event = facts.events().get(scans++);
                    posReplayed++;
                    changed.add(event.instrument());
                    var old = active.getOrDefault(event.instrument(), new Holding(BigDecimal.ZERO, null, null));
                    var quantity = event.kind().equals("OPENING") ? event.quantity() : old.quantity().add(event.quantity());
                    active.put(event.instrument(), new Holding(quantity,
                            event.nominalAfter() == null ? old.nominal() : event.nominalAfter(),
                            event.nominalCurrency() == null ? old.nominalCurrency() : event.nominalCurrency()));
                } while (scans < facts.events().size() && facts.events().get(scans).day().equals(effectDay));
                for (var id : changed) {
                    var quantity = active.get(id).quantity();
                    badQuantity |= quantity.signum() < 0;
                    if (quantity.signum() == 0) active.remove(id);
                }
            }
            String reason = undated || disputed ? "incomplete_history" : badQuantity ? "position_conflict"
                    : latestOpening != null && day.isBefore(latestOpening) ? "before_opening"
                    : pending > 0 ? "unvalued_settlement" : null;
            if (reason != null) {
                slices.put(day, new Slice(Map.of(), Map.of(), reason));
            } else {
                slices.put(day, new Slice(Map.copyOf(balances), Map.copyOf(active), null));
                if (priceDays.contains(day)) {
                    active.keySet().forEach(id -> heldRange.merge(id, new Range(day, day), (a, b) -> new Range(a.from(), b.through())));
                }
            }
            if (openEndedPending == 0) {
                var pendingList = new ArrayList<LocalDate>();
                activeDeadlines.forEach((d, count) -> {
                    for (int i = 0; i < count; i++) pendingList.add(d);
                });
                statesAfter.put(day, new CheckpointState(Map.copyOf(balances), Map.copyOf(active),
                        latestOpening, badQuantity, disputed, undated, List.copyOf(pendingList)));
            }
        }

        int calls = 0;
        var closes = new HashMap<Long, Map<LocalDate, MarketDataCandle>>();
        var unavailable = new HashSet<Long>();
        for (var entry : heldRange.entrySet()) {
            var instrument = instrumentById.get(entry.getKey());
            var range = entry.getValue();
            if (instrument == null || instrument.isin() == null) continue;
            if (!market.isConfigured()) {
                unavailable.add(entry.getKey());
                continue;
            }
            var points = new HashMap<LocalDate, MarketDataCandle>();
            var duplicates = new HashSet<LocalDate>();
            for (var start = range.from(); !start.isAfter(range.through()); start = start.plusDays(365)) {
                var finish = start.plusDays(364).isBefore(range.through()) ? start.plusDays(364) : range.through();
                calls++;
                try {
                    var loaded = forceRefresh
                            ? market.issueHistory(instrument.ticker(), instrument.isin(), start, finish, true)
                            : market.issueHistory(instrument.ticker(), instrument.isin(), start, finish);
                    for (var point : loaded.orElse(List.of())) {
                        if (valid(instrument, point, start, finish) && points.putIfAbsent(point.date(), point) != null) {
                            duplicates.add(point.date());
                        }
                    }
                } catch (MarketDataUnavailableException ignored) {
                    unavailable.add(entry.getKey());
                    // A missing series block is represented by absent points, never a zero or carry-forward.
                }
            }
            duplicates.forEach(points::remove);
            if (!points.isEmpty()) {
                var first = points.values().iterator().next();
                if (points.values().stream().allMatch(c -> c.instrument().sameListing(first.instrument())
                        && c.source().equals(first.source()))) closes.put(entry.getKey(), points);
            }
        }
        return new ReplayResult(instrumentById, slices, statesAfter, closes, Set.copyOf(unavailable),
                calls, posReplayed, cashReplayed);
    }

    private Value value(LocalDate day, Slice slice, Map<Long, Map<LocalDate, MarketDataCandle>> closes, ExchangeRateProvider.Book fx) {
        if (slice.reason() != null) return Value.gap(slice.reason());
        var securities = BigDecimal.ZERO;
        for (var entry : slice.holdings().entrySet()) {
            var candle = closes.getOrDefault(entry.getKey(), Map.of()).get(day);
            if (candle == null) return Value.gap("missing_close");
            var holding = entry.getValue();
            var price = candle.close();
            if (holding.nominal() != null) {
                var bond = candle.bondPrice();
                if (bond == null || bond.nominal().compareTo(holding.nominal()) != 0
                        || !candle.currency().equals(holding.nominalCurrency())) return Value.gap("bond_nominal_mismatch");
                price = holding.nominal().multiply(bond.cleanPercent()).movePointLeft(2).add(bond.accruedInterest());
            }
            if (price == null) return Value.gap("missing_close");
            var converted = LedgerFinancials.convert(price.multiply(holding.quantity()), candle.currency(), day, Currency.RUB, fx);
            if (converted == null) return Value.gap("missing_fx");
            securities = securities.add(converted);
        }
        BigDecimal total = securities;
        for (var balance : slice.cash().entrySet()) {
            var converted = LedgerFinancials.convert(balance.getValue(), balance.getKey(), day, Currency.RUB, fx);
            if (converted == null) return new Value(null, securities, "missing_fx");
            total = total.add(converted);
        }
        return new Value(total, securities, null);
    }

    private boolean valid(Instrument instrument, MarketDataCandle point, LocalDate from, LocalDate through) {
        return isValidCandle(instrument.isin(), instrument.currency(), point, from, through);
    }

    /**
     * Общая проверка подлинности дневной свечи (эмитент, ISIN, валюта, внешний источник, несинтетическая цена).
     */
    public static boolean isValidCandle(String expectedIsin, String expectedCurrency, MarketDataCandle point,
                                        LocalDate from, LocalDate through) {
        if (expectedIsin == null || expectedCurrency == null
                || point == null || point.date() == null || point.date().isBefore(from) || point.date().isAfter(through)
                || point.instrument() == null || !point.instrument().isValid() || !expectedIsin.equals(point.instrument().isin())
                || !expectedCurrency.equals(point.currency()) || !("moex-iss".equals(point.source()) || "t-invest".equals(point.source()))
                || point.valuationPrice() == null || point.valuationPrice().signum() <= 0) return false;
        if (!point.instrument().isBond()) return point.bondPrice() == null && point.close() != null
                && point.close().compareTo(point.valuationPrice()) == 0;
        var bond = point.bondPrice();
        return point.close() == null && bond != null && bond.isValid() && point.date().equals(bond.marketDate())
                && point.observedAt() != null && !point.observedAt().isAfter(Instant.now())
                && point.date().equals(point.observedAt().atZone(MarketCalendar.MOSCOW).toLocalDate())
                && bond.dirtyPrice().compareTo(point.valuationPrice()) == 0;
    }
}
