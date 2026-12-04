package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.ManualLedgerPosition.Basis;
import com.mikhail.portfolio.ledger.ManualLedgerPosition.ExactAmount;
import com.mikhail.portfolio.ledger.ManualLedgerPosition.InconsistentHistory;
import com.mikhail.portfolio.ledger.ManualLedgerRepository.Opening;
import com.mikhail.portfolio.ledger.ManualLedgerRepository.TradeFact;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/** Replay consumes a partial order, not the physical order of rows or receipt times. */
final class LedgerTradeReplay {
    private static final int MAX_AMBIGUOUS_TRADES = 12;
    private static final int MAX_STATES = 4096;

    record Result(ManualLedgerPosition position, boolean orderPartial) {}
    private record Projection(Set<ManualLedgerPosition> alternatives, boolean orderPartial) {
        BigDecimal quantity() { return alternatives.iterator().next().quantity(); }
    }
    private record ExecutionOrder(List<BitSet> dependencies, boolean ambiguous) {}
    private record ClosedBoundary(List<TradeFact> closed, List<TradeFact> remaining) {}
    private record State(long applied, ManualLedgerPosition position) {}
    private static final class TooManyOrders extends RuntimeException {}
    private static final class Arc {
        private final int end;
        private BigDecimal residual;
        private Arc reverse;

        private Arc(int end, BigDecimal residual) {
            this.end = end;
            this.residual = residual;
        }
    }

    static Result project(Opening opening, List<TradeFact> facts) {
        var days = new TreeMap<LocalDate, List<TradeFact>>();
        for (var fact : facts) days.computeIfAbsent(fact.tradeDate(), ignored -> new ArrayList<>()).add(fact);
        var projection = new Projection(Set.of(ManualLedgerPosition.startingAt(opening)), false);
        for (var trades : days.values()) projection = projectDay(projection, trades);
        var alternatives = projection.alternatives();
        var sample = alternatives.iterator().next();
        var common = sample.basis().orElse(null);
        for (var alternative : alternatives) common = intersect(common, alternative.basis().orElse(null));
        boolean disputed = alternatives.stream().anyMatch(ManualLedgerPosition::basisDisputed)
                || alternatives.stream().anyMatch(p -> !p.basis().equals(sample.basis()));
        return new Result(new ManualLedgerPosition(sample.quantity(), Optional.ofNullable(common), disputed), projection.orderPartial());
    }

    private static Projection projectDay(Projection start, List<TradeFact> trades) {
        if (trades.stream().allMatch(TradeFact::isPurchase) || trades.stream().noneMatch(TradeFact::isPurchase)) {
            return projectSegment(start, trades, null);
        }
        var order = executionOrder(trades);
        var boundary = lastProvenClose(start.quantity(), trades, order.dependencies());
        if (boundary == null) return projectSegment(start, trades, order);

        // Still check the old segment for impossible prefixes. At its proven zero, both the old
        // basis and its order uncertainty are gone, even if it exceeded the enumeration budget.
        var closed = projectSegment(start, boundary.closed(), null);
        return projectSegment(closed, boundary.remaining(), null);
    }

    private static ClosedBoundary lastProvenClose(BigDecimal start, List<TradeFact> trades, List<BitSet> dependencies) {
        var remaining = trades.stream().map(TradeFact::quantity).reduce(start, BigDecimal::add);
        if (remaining.signum() <= 0) return null;

        var indices = new ArrayList<Integer>(trades.size());
        for (int i = 0; i < trades.size(); i++) indices.add(i);
        // At a proven split, every fact on the right has at least as many predecessors as
        // the size of the left, while each fact on the left has fewer. Sorting only finds
        // candidates; incomparable facts get no economic ordering from their indices.
        indices.sort(Comparator.comparingInt(i -> dependencies.get(i).cardinality()));
        int requiredBySuffix = trades.size();
        for (int split = trades.size() - 1; split > 0; split--) {
            int current = indices.get(split);
            remaining = remaining.subtract(trades.get(current).quantity());
            var required = dependencies.get(current);
            int firstMissing = 0;
            while (firstMissing < requiredBySuffix && required.get(indices.get(firstMissing))) firstMissing++;
            requiredBySuffix = firstMissing;
            if (remaining.signum() == 0 && requiredBySuffix == split) {
                return new ClosedBoundary(indices.subList(0, split).stream().map(trades::get).toList(),
                        indices.subList(split, trades.size()).stream().map(trades::get).toList());
            }
        }
        return null;
    }

    private static Projection projectSegment(Projection start, List<TradeFact> trades, ExecutionOrder order) {
        var starts = start.alternatives();
        try {
            var ends = projectTrades(starts, trades, order);
            return new Projection(ends, start.orderPartial() && ends.iterator().next().quantity().signum() != 0);
        } catch (TooManyOrders limit) {
            var end = trades.stream().map(TradeFact::quantity).reduce(start.quantity(), BigDecimal::add).stripTrailingZeros();
            boolean disputed = end.signum() > 0 && (starts.stream().anyMatch(ManualLedgerPosition::basisDisputed)
                    || trades.stream().anyMatch(t -> t.cashDisputed() || t.feeDisputed()));
            var basis = end.signum() == 0 ? null : uniformBasis(starts, trades, end);
            boolean partial = end.signum() != 0 && (basis == null || basis.acquisitionCost() == null
                    || !basis.capitalizedPurchaseFeeComplete() || basis.confirmedTotal() == null);
            return new Projection(Set.of(new ManualLedgerPosition(end, Optional.ofNullable(basis), disputed)), partial);
        }
    }

    private static Set<ManualLedgerPosition> projectTrades(Set<ManualLedgerPosition> starts, List<TradeFact> trades, ExecutionOrder order) {
        if (trades.stream().noneMatch(TradeFact::isPurchase) || purchasesAreAdditive(starts, trades)) {
            return fold(starts, trades);
        }
        if (order == null) order = executionOrder(trades);
        var dependencies = order.dependencies();
        if (!order.ambiguous()) return fold(starts, ordered(trades, dependencies));
        requireSupportedPrefixes(starts.iterator().next().quantity(), trades, dependencies);
        if (trades.size() > MAX_AMBIGUOUS_TRADES) throw new TooManyOrders();
        var visited = new HashSet<State>();
        var ends = new HashSet<ManualLedgerPosition>();
        for (var start : starts) visit(new State(0, start), trades, dependencies, visited, ends);
        return ends;
    }

    private static ExecutionOrder executionOrder(List<TradeFact> trades) {
        var dependencies = new ArrayList<BitSet>(trades.size());
        for (int i = 0; i < trades.size(); i++) dependencies.add(new BitSet());
        boolean ambiguous = false;
        for (int i = 0; i < trades.size(); i++) {
            for (int j = i + 1; j < trades.size(); j++) {
                var left = trades.get(i);
                var right = trades.get(j);
                if (precedes(left, right)) dependencies.get(j).set(i);
                else if (precedes(right, left)) dependencies.get(i).set(j);
                else if (!commute(left, right)) ambiguous = true;
            }
        }
        return new ExecutionOrder(dependencies, ambiguous);
    }

    private static boolean commute(TradeFact a, TradeFact b) {
        return ((!a.isPurchase() && !b.isPurchase()) && !a.adjusted() && !b.adjusted())
                || (completePurchase(a) && completePurchase(b) && a.cashCurrency().equals(b.cashCurrency()));
    }

    private static boolean purchasesAreAdditive(Set<ManualLedgerPosition> starts, List<TradeFact> trades) {
        var currency = trades.getFirst().cashCurrency();
        var empty = ManualLedgerPosition.startingAt(null);
        if (trades.stream().anyMatch(t -> !t.isPurchase() || t.adjusted() || !currency.equals(t.cashCurrency()))) return false;
        var terms = new ArrayList<Basis>();
        for (var trade : trades) terms.add(empty.apply(trade).basis().orElse(null));
        for (var start : starts) {
            if (start.quantity().signum() > 0) terms.add(start.basis().orElse(null));
        }
        // A shared known component keeps the accumulator present for every intermediate order.
        return terms.stream().allMatch(b -> b != null && currency.equals(b.currency()))
                && (terms.stream().allMatch(b -> b.acquisitionCost() != null)
                || terms.stream().allMatch(b -> b.knownCapitalizedPurchaseFee() != null)
                || terms.stream().allMatch(b -> b.confirmedTotal() != null));
    }

    private static boolean completePurchase(TradeFact trade) {
        return trade.isPurchase() && !trade.adjusted() && !trade.cashDisputed() && !trade.feeDisputed()
                && !trade.cashCanceled() && !trade.feeCanceled() && trade.cashCurrency().equals(trade.priceCurrency())
                && (trade.feeAmount() == null || trade.cashCurrency().equals(trade.feeCurrency()));
    }

    private static Basis uniformBasis(Set<ManualLedgerPosition> starts, List<TradeFact> trades, BigDecimal quantity) {
        if (trades.stream().anyMatch(TradeFact::adjusted)) return null;
        var empty = ManualLedgerPosition.startingAt(null);
        var terms = new ArrayList<ManualLedgerPosition>();
        starts.stream().filter(s -> s.quantity().signum() > 0).forEach(terms::add);
        trades.stream().filter(TradeFact::isPurchase).map(empty::apply).forEach(terms::add);
        if (terms.isEmpty() || terms.stream().anyMatch(t -> t.basis().isEmpty())) return null;
        var currency = terms.getFirst().basis().orElseThrow().currency();
        if (terms.stream().anyMatch(t -> !currency.equals(t.basis().orElseThrow().currency()))) return null;

        // A common per-unit component survives every proportional sale, even a full close before a later purchase.
        var acquisition = uniformAmount(terms, quantity, Basis::acquisitionCost);
        var fee = uniformAmount(terms, quantity, b -> b.capitalizedPurchaseFee().orElse(null));
        var total = uniformAmount(terms, quantity, Basis::confirmedTotal);
        return acquisition == null && fee == null && total == null ? null : new Basis(currency, acquisition, fee, fee != null, total);
    }

    private static ExactAmount uniformAmount(List<ManualLedgerPosition> terms, BigDecimal quantity, Function<Basis, ExactAmount> part) {
        ExactAmount unit = null;
        for (var term : terms) {
            var value = part.apply(term.basis().orElseThrow());
            if (value == null) return null;
            var rate = value.retain(BigDecimal.ONE, term.quantity());
            if (unit != null && !unit.equals(rate)) return null;
            unit = rate;
        }
        return unit == null ? null : unit.retain(quantity, BigDecimal.ONE);
    }

    private static boolean precedes(TradeFact a, TradeFact b) {
        return a.executionTime() != null && a.executionTime().precedes(b.executionTime());
    }

    private static Set<ManualLedgerPosition> fold(Set<ManualLedgerPosition> starts, List<TradeFact> ordered) {
        var ends = new HashSet<ManualLedgerPosition>();
        for (var state : starts) {
            for (var t : ordered) state = state.apply(t);
            ends.add(state);
        }
        return ends;
    }

    // All non-commuting pairs are ordered in this branch. Ties among commuting facts don't choose a result.
    private static List<TradeFact> ordered(List<TradeFact> trades, List<BitSet> dependencies) {
        var path = new ArrayList<TradeFact>(trades.size());
        var applied = new BitSet();
        while (path.size() < trades.size()) {
            int before = path.size();
            for (int i = 0; i < trades.size(); i++) {
                if (!applied.get(i) && dependencies.get(i).isEmpty()) {
                    path.add(trades.get(i));
                    applied.set(i);
                    for (var entry : dependencies) entry.clear(i);
                }
            }
            if (path.size() == before) throw new InconsistentHistory("Contradictory execution order");
        }
        return path;
    }

    private static void visit(State state, List<TradeFact> trades, List<BitSet> dependencies,
                              Set<State> visited, Set<ManualLedgerPosition> ends) {
        if (!visited.add(state)) return;
        if (visited.size() > MAX_STATES) throw new TooManyOrders();
        if (Long.bitCount(state.applied()) == trades.size()) {
            ends.add(state.position());
            return;
        }
        for (int i = 0; i < trades.size(); i++) {
            long bit = 1L << i;
            if ((state.applied() & bit) != 0) continue;
            var required = dependencies.get(i).toLongArray();
            if (required.length != 0 && (state.applied() & required[0]) != required[0]) continue;
            visit(new State(state.applied() | bit, state.position().apply(trades.get(i))), trades, dependencies, visited, ends);
        }
    }

    private static void requireSupportedPrefixes(BigDecimal starting, List<TradeFact> trades, List<BitSet> dependencies) {
        var sales = trades.stream().filter(t -> !t.isPurchase()).map(t -> t.quantity().negate())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        var needed = sales.subtract(starting);
        if (needed.signum() <= 0) return;

        // Every admissible prefix is closed under predecessors. A minimum cut finds its worst
        // net quantity without enumerating orders; cutting a precedence edge costs more than all sales.
        int source = trades.size();
        int sink = source + 1;
        var graph = new ArrayList<List<Arc>>(sink + 1);
        for (int i = 0; i <= sink; i++) graph.add(new ArrayList<>());
        var precedence = sales.add(BigDecimal.ONE);
        for (int i = 0; i < source; i++) {
            var trade = trades.get(i);
            if (trade.isPurchase()) connect(graph, i, sink, trade.quantity());
            else connect(graph, source, i, trade.quantity().negate());
            for (int prior = dependencies.get(i).nextSetBit(0); prior >= 0; prior = dependencies.get(i).nextSetBit(prior + 1)) {
                connect(graph, i, prior, precedence);
            }
        }
        var parent = new Arc[sink + 1];
        while (needed.signum() > 0 && findPath(graph, source, sink, parent)) {
            var flow = needed;
            for (int i = sink; i != source; i = parent[i].reverse.end) flow = flow.min(parent[i].residual);
            for (int i = sink; i != source; i = parent[i].reverse.end) {
                var edge = parent[i];
                edge.residual = edge.residual.subtract(flow);
                edge.reverse.residual = edge.reverse.residual.add(flow);
            }
            needed = needed.subtract(flow);
        }
        if (needed.signum() > 0) throw new InconsistentHistory("A possible execution order is unsupported by the holdings");
    }

    private static void connect(List<List<Arc>> graph, int from, int to, BigDecimal capacity) {
        var forward = new Arc(to, capacity);
        var reverse = new Arc(from, BigDecimal.ZERO);
        forward.reverse = reverse;
        reverse.reverse = forward;
        graph.get(from).add(forward);
        graph.get(to).add(reverse);
    }

    private static boolean findPath(List<List<Arc>> graph, int source, int sink, Arc[] parent) {
        Arrays.fill(parent, null);
        var pending = new ArrayDeque<Integer>();
        pending.add(source);
        while (!pending.isEmpty()) {
            for (var edge : graph.get(pending.remove())) {
                if (edge.end == source || parent[edge.end] != null || edge.residual.signum() == 0) continue;
                parent[edge.end] = edge;
                if (edge.end == sink) return true;
                pending.add(edge.end);
            }
        }
        return false;
    }

    private static Basis intersect(Basis a, Basis b) {
        if (a == null || b == null || !a.currency().equals(b.currency())) return null;
        var acquisition = shared(a.acquisitionCost(), b.acquisitionCost());
        var fee = shared(a.knownCapitalizedPurchaseFee(), b.knownCapitalizedPurchaseFee());
        var total = shared(a.confirmedTotal(), b.confirmedTotal());
        if (acquisition == null && fee == null && total == null) return null;
        return new Basis(a.currency(), acquisition, fee, fee != null && a.capitalizedPurchaseFeeComplete()
                && b.capitalizedPurchaseFeeComplete(), total);
    }

    private static <T> T shared(T a, T b) {
        return Objects.equals(a, b) ? a : null;
    }
}
