package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Security;
import com.mikhail.common.domain.Transaction;
import com.mikhail.common.domain.TransactionType;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.VerifiedListing;
import com.mikhail.portfolio.repository.SecurityRepository.ListingEvidence;
import com.mikhail.portfolio.error.NoExchangeRateException;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import com.mikhail.portfolio.repository.PositionRepository;
import com.mikhail.portfolio.repository.SecurityRepository;
import com.mikhail.portfolio.repository.TransactionRepository;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import com.mikhail.portfolio.web.ValueHistoryDto;
import com.mikhail.portfolio.web.ValueHistoryPointDto;
import com.mikhail.portfolio.web.ValueHistoryPointDto.Gap;
import com.mikhail.portfolio.web.ValueHistoryPointDto.Reason;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Дневная оценка legacy-позиций; неполные точки не сводятся в рыночный итог. */
@Service
public class ValueHistoryService {
    private static final int DEFAULT_DAYS = 30;
    private static final int MAX_DAYS = 365;
    private final PortfolioService portfolios;
    private final TransactionRepository transactions;
    private final PositionRepository positions;
    private final SecurityRepository securities;
    private final MarketDataClient market;
    private final ExchangeRateProvider exchangeRates;

    public ValueHistoryService(PortfolioService portfolios, TransactionRepository transactions,
                               PositionRepository positions, SecurityRepository securities,
                               MarketDataClient market, ExchangeRateProvider exchangeRates) {
        this.portfolios = portfolios;
        this.transactions = transactions;
        this.positions = positions;
        this.securities = securities;
        this.market = market;
        this.exchangeRates = exchangeRates;
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ValueHistoryDto history(OwnerIdentity owner, Long portfolioId, Integer daysRequested) {
        var portfolio = portfolios.getById(owner, portfolioId);
        Currency base = Currency.fromCode(portfolio.getBaseCurrency());
        if (base == null) throw new NoExchangeRateException(portfolio.getBaseCurrency());
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        int days = daysRequested == null ? DEFAULT_DAYS : Math.max(1, Math.min(MAX_DAYS, daysRequested));
        LocalDate start = today.minusDays(days - 1L);
        var operations = LegacyPositionBasis.sorted(transactions.findByPortfolioId(portfolioId, null), today);
        var holdings = positions.findByPortfolioId(portfolioId);
        if (operations.isEmpty() && holdings.isEmpty()) return new ValueHistoryDto(portfolioId, base, "no-data", List.of());

        var unknown = LegacyPositionBasis.unreconciled(holdings, LegacyPositionBasis.replay(operations, base, null));
        var tickers = new TreeSet<String>();
        var fxDates = new HashSet<LocalDate>();
        var currencies = new HashSet<Currency>();
        for (var tx : operations) {
            if (tx.type() != TransactionType.DIVIDEND) tickers.add(tx.ticker());
            if (tx.currency() != base) {
                fxDates.add(LegacyPositionBasis.day(tx));
                currencies.add(tx.currency());
            }
        }
        var listings = heldListings(start, today, operations, securities.listingEvidence(portfolioId), base);
        var closes = new HashMap<String, Map<LocalDate, MarketDataCandle>>();
        for (String ticker : tickers) {
            if (unknown.contains(ticker)) continue;
            var history = prices(listings.getOrDefault(ticker, Map.of()), start, today);
            if (!history.isEmpty()) {
                closes.put(ticker, history);
                fxDates.addAll(history.keySet());
            }
        }

        var rates = exchangeRates.load(fxDates, currencies, base);
        var points = points(start, today, operations, unknown, closes, rates, base);
        return new ValueHistoryDto(portfolioId, base, closes.isEmpty() ? "no-market-data" : "market-data", points);
    }

    /** Replays dated evidence alongside quantities, never reading the current holding's binding. */
    private static Map<String, Map<LocalDate, VerifiedListing>> heldListings(LocalDate start, LocalDate today,
            List<Transaction> ops, List<ListingEvidence> evidence, Currency base) {
        var holdings = new HashMap<String, LegacyPositionBasis.State>();
        var active = new HashMap<String, VerifiedListing>();
        var result = new HashMap<String, Map<LocalDate, VerifiedListing>>();
        var byTrade = new HashMap<Long, VerifiedListing>();
        var observed = new ArrayList<ListingEvidence>();
        for (var item : evidence) {
            if (item.tradeId() == null) observed.add(item);
            else if (item.listing() != null) byTrade.put(item.tradeId(), item.listing());
        }
        Instant now = Instant.now();
        int tx = 0;
        int observation = 0;
        for (LocalDate day = start; !day.isAfter(today); day = day.plusDays(1)) {
            Instant end = day.plusDays(1).atStartOfDay(MarketCalendar.MOSCOW).toInstant();
            while (tx < ops.size() && ops.get(tx).executedAt().toInstant().isBefore(end)) {
                Instant time = ops.get(tx).executedAt().toInstant();
                while (observation < observed.size() && observed.get(observation).effectiveAt().isBefore(time)) {
                    observe(observed.get(observation++), holdings, active);
                }
                int next = tx + 1;
                while (next < ops.size() && ops.get(next).executedAt().toInstant().equals(time)) next++;
                applyTrades(ops.subList(tx, next), holdings, active, byTrade, base);
                tx = next;
            }
            while (observation < observed.size() && observed.get(observation).effectiveAt().isBefore(end)
                    && !observed.get(observation).effectiveAt().isAfter(now)) {
                observe(observed.get(observation++), holdings, active);
            }
            for (var entry : active.entrySet()) {
                result.computeIfAbsent(entry.getKey(), key -> new HashMap<>()).put(day, entry.getValue());
            }
        }
        return result;
    }

    private static void observe(ListingEvidence event, Map<String, LegacyPositionBasis.State> holdings,
                                Map<String, VerifiedListing> active) {
        var before = holdings.get(event.ticker());
        if (event.listing() == null || before == null || before.inconsistent || before.quantity.signum() <= 0
                || !before.currency.getCode().equals(event.listing().currency())) active.remove(event.ticker());
        else active.put(event.ticker(), event.listing());
    }

    private static void applyTrades(List<Transaction> group, Map<String, LegacyPositionBasis.State> holdings,
            Map<String, VerifiedListing> active, Map<Long, VerifiedListing> byTrade, Currency base) {
        var sales = new HashMap<String, BigDecimal>();
        var bought = new HashSet<String>();
        var touched = new HashSet<String>();
        var witnessed = new HashMap<String, Set<VerifiedListing>>();
        for (var operation : group) {
            if (operation.type() == TransactionType.DIVIDEND) continue;
            String ticker = operation.ticker();
            touched.add(ticker);
            if (operation.type() == TransactionType.SELL) sales.merge(ticker, operation.quantity(), BigDecimal::add);
            else {
                bought.add(ticker);
                var listing = byTrade.get(operation.id());
                if (listing != null) witnessed.computeIfAbsent(ticker, key -> new HashSet<>()).add(listing);
            }
        }
        for (var ticker : touched) {
            var before = holdings.get(ticker);
            var listings = witnessed.getOrDefault(ticker, Set.of());
            if (before == null) {
                if (listings.size() == 1) active.put(ticker, listings.iterator().next());
            } else if (listings.stream().anyMatch(listing -> !listing.equals(active.get(ticker)))
                    || (bought.contains(ticker) && sales.getOrDefault(ticker, BigDecimal.ZERO).compareTo(before.quantity) >= 0)) {
                // A timestamp does not prove which of a simultaneous sale and purchase went first.
                active.remove(ticker);
            }
        }
        for (var operation : group) LegacyPositionBasis.apply(holdings, operation, base, null);
        for (var ticker : touched) {
            var after = holdings.get(ticker);
            var listing = active.get(ticker);
            if (after == null || after.inconsistent || after.quantity.signum() <= 0
                    || (listing != null && !after.currency.getCode().equals(listing.currency()))) active.remove(ticker);
        }
    }

    private Map<LocalDate, MarketDataCandle> prices(Map<LocalDate, VerifiedListing> listings,
                                                    LocalDate start, LocalDate today) {
        var result = new HashMap<LocalDate, MarketDataCandle>();
        for (LocalDate day = start; !day.isAfter(today);) {
            var listing = listings.get(day);
            if (listing == null) {
                day = day.plusDays(1);
                continue;
            }
            var next = day.plusDays(1);
            while (listing.equals(listings.get(next))) next = next.plusDays(1);
            result.putAll(prices(listing, day, next.minusDays(1)));
            day = next;
        }
        return result;
    }

    private Map<LocalDate, MarketDataCandle> prices(VerifiedListing binding, LocalDate from, LocalDate through) {
        String isin = binding.isin();
        var prices = new HashMap<LocalDate, MarketDataCandle>();
        var duplicates = new HashSet<LocalDate>();
        try {
            for (var point : market.history(binding, from, through).orElse(List.of())) {
                if (!valid(point, isin, from, through) || point.instrument().isBond()
                        || !binding.matches(point.source(),point.currency(),point.instrument())) continue;
                if (prices.putIfAbsent(point.date(), point) != null) duplicates.add(point.date());
            }
        } catch (MarketDataUnavailableException unavailable) {
            return Map.of();
        }
        duplicates.forEach(prices::remove);
        if (!prices.isEmpty()) {
            var first = prices.values().iterator().next();
            if (prices.values().stream().anyMatch(point -> !first.instrument().sameListing(point.instrument())
                    || !first.currency().equals(point.currency()) || !first.source().equals(point.source()))) return Map.of();
        }
        return prices;
    }

    private static boolean valid(MarketDataCandle point, String isin, LocalDate from, LocalDate through) {
        if (point == null || point.date() == null || point.date().isBefore(from) || point.date().isAfter(through)
                || point.instrument() == null || !point.instrument().isValid()
                || isin != null && !isin.equals(point.instrument().isin())
                || Currency.fromCode(point.currency()) == null
                || !("t-invest".equals(point.source()) || "moex-iss".equals(point.source()))
                || point.valuationPrice() == null || point.valuationPrice().signum() <= 0) return false;
        if (!point.instrument().isBond()) {
            return point.bondPrice() == null && point.close() != null && point.close().compareTo(point.valuationPrice()) == 0;
        }
        return isin != null && point.close() == null && point.bondPrice() != null && point.bondPrice().isValid()
                && point.date().equals(point.bondPrice().marketDate()) && point.observedAt() != null
                && !point.observedAt().isAfter(Instant.now())
                && point.date().equals(point.observedAt().atZone(MarketCalendar.MOSCOW).toLocalDate())
                && point.bondPrice().dirtyPrice().compareTo(point.valuationPrice()) == 0;
    }

    private List<ValueHistoryPointDto> points(LocalDate start, LocalDate today, List<Transaction> ops,
            Set<String> unknown, Map<String, Map<LocalDate, MarketDataCandle>> prices,
            ExchangeRateProvider.Book rates, Currency base) {
        var result = new ArrayList<ValueHistoryPointDto>();
        var state = new java.util.TreeMap<String, LegacyPositionBasis.State>();
        var flowGaps = new TreeSet<String>();
        BigDecimal invested = BigDecimal.ZERO;
        int i = 0;
        for (LocalDate day = start; !day.isAfter(today); day = day.plusDays(1)) {
            while (i < ops.size() && !LegacyPositionBasis.day(ops.get(i)).isAfter(day)) {
                var tx = ops.get(i++);
                LegacyPositionBasis.apply(state, tx, base, null);
                var cash = switch (tx.type()) {
                    case BUY -> tx.netAmount();
                    case SELL -> tx.commission().subtract(tx.grossAmount());
                    case DIVIDEND -> tx.grossAmount().negate();
                };
                var converted = rates.convert(cash, tx.currency(), base, LegacyPositionBasis.day(tx));
                if (converted == null) flowGaps.add(tx.ticker());
                else invested = invested.add(converted);
            }
            var gaps = new ArrayList<Gap>();
            new TreeSet<>(unknown).forEach(ticker -> gaps.add(new Gap(ticker, Reason.HOLDING_UNVERIFIED)));
            var bondObservations = new ArrayList<String>();
            BigDecimal total = BigDecimal.ZERO;
            for (var entry : state.entrySet()) {
                var ticker = entry.getKey();
                if (unknown.contains(ticker) || entry.getValue().quantity.signum() == 0) continue;
                var point = prices.getOrDefault(ticker, Map.of()).get(day);
                var holding = entry.getValue();
                if (point == null || !holding.currency.getCode().equals(point.currency())) {
                    gaps.add(new Gap(ticker, Reason.PRICE_UNAVAILABLE));
                    continue;
                }
                var converted = rates.convert(holding.quantity.multiply(point.valuationPrice()), holding.currency, base, day);
                if (converted == null) gaps.add(new Gap(ticker, Reason.VALUATION_FX_UNAVAILABLE));
                else {
                    total = total.add(converted);
                    if (point.bondPrice() != null) bondObservations.add(ticker);
                }
            }
            BigDecimal completeValue = gaps.isEmpty() ? total.setScale(2, RoundingMode.HALF_UP) : null;
            for (var missing : flowGaps) gaps.add(new Gap(missing, Reason.CASH_FLOW_FX_UNAVAILABLE));
            result.add(new ValueHistoryPointDto(day, completeValue,
                    flowGaps.isEmpty() ? invested.setScale(2, RoundingMode.HALF_UP) : null,
                    List.copyOf(gaps), List.copyOf(bondObservations)));
        }
        return result;
    }
}
