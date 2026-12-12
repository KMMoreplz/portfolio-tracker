package com.mikhail.marketdata.service;

import com.mikhail.common.marketdata.VerifiedListing;

import com.mikhail.common.marketdata.AmbiguousInstrumentException;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.MarketDataProvider;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.marketdata.cache.MarketCache;
import com.mikhail.marketdata.cache.MarketCache.Region;
import com.mikhail.marketdata.config.QuoteFreshnessProperties;
import com.mikhail.marketdata.repository.InstrumentHistoryRepository;
import com.mikhail.marketdata.repository.PriceQuoteRepository;
import com.mikhail.marketdata.resilience.ExternalSourceUnavailableException;
import com.mikhail.marketdata.resilience.ResilienceExecutor;
import com.mikhail.marketdata.web.dto.QuoteCandleDto;
import com.mikhail.marketdata.web.dto.QuoteDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.HashSet;

/** Рыночная свежесть по времени рынка, а не по времени вызова поставщика. */
@Service
public class QuoteService {

    private static final Logger log = LoggerFactory.getLogger(QuoteService.class);

    private final List<MarketDataProvider> providers;
    private final ResilienceExecutor resilience;
    private static final BigDecimal MAX_PRICE = new BigDecimal("999999999999.99999999");

    private final PriceQuoteRepository priceQuoteRepository;
    private final QuoteFreshnessProperties freshness;
    private final MarketCache cache;
    private final InstrumentHistoryRepository historyRepository;
    private final TransactionTemplate transactions;

    public QuoteService(
            List<MarketDataProvider> providers,
            ResilienceExecutor resilience,
            PriceQuoteRepository priceQuoteRepository, QuoteFreshnessProperties freshness, MarketCache cache) {
        this(providers, resilience, priceQuoteRepository, freshness, cache, null, null);
    }

    @Autowired
    public QuoteService(
            List<MarketDataProvider> providers,
            ResilienceExecutor resilience,
            PriceQuoteRepository priceQuoteRepository, QuoteFreshnessProperties freshness, MarketCache cache,
            InstrumentHistoryRepository historyRepository, PlatformTransactionManager transactionManager) {
        this.providers = providers;
        this.resilience = resilience;
        this.priceQuoteRepository = priceQuoteRepository;
        this.freshness = freshness;
        this.cache = cache;
        this.historyRepository = historyRepository;
        this.transactions = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    /** Наблюдение внешнего источника (без fallback); время получения фиксируется после ответа. */
    public Optional<QuoteObservation> fetchLiveQuote(String ticker) {
        return fetchLiveQuote(ticker, null);
    }

    private Optional<QuoteObservation> fetchLiveQuote(String ticker, String expectedIsin) {
        return fetch(ticker, expectedIsin, null);
    }

    public Optional<QuoteObservation> fetchVerifiedQuote(VerifiedListing route) {
        return fetch(route.ticker(), route.isin(), route);
    }

    private Optional<QuoteObservation> fetch(String ticker, String expectedIsin, VerifiedListing route) {
        QuoteObservation latest = null;
        for (MarketDataProvider provider : providers) {
            if (!provider.isEnabled() || route != null && !route.source().equals(provider.sourceName())) continue;
            try {
                Optional<Quote> quote = resilience.execute(
                        provider.sourceName(), () -> route == null ? provider.findQuote(ticker, expectedIsin) : provider.findVerifiedQuote(route));
                Instant capturedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                if (quote.isPresent() && isAdmissible(provider, ticker, quote.get(), capturedAt)) {
                    Quote candidate = quote.get();
                    if (route != null && !route.matches(candidate.source(), candidate.currency(), candidate.instrument())) continue;
                    if (latest != null && !compatible(candidate, latest.quote())) continue;
                    if (latest == null || candidate.quotedAt().isAfter(latest.quote().quotedAt())) {
                        latest = new QuoteObservation(candidate, capturedAt);
                    }
                    if (!candidate.quotedAt().isBefore(capturedAt.minus(freshness.freshFor()))) {
                        return Optional.of(latest);
                    }
                }
            } catch (ExternalSourceUnavailableException exception) {
                log.warn("Источник '{}' недоступен для {}: {}",
                        provider.sourceName(), ticker, exception.getCause() != null
                                ? exception.getCause().getMessage() : exception.getMessage());
            }
        }
        return Optional.ofNullable(latest);
    }

    private boolean isAdmissible(MarketDataProvider provider, String ticker, Quote quote, Instant capturedAt) {
        return ticker.equals(quote.ticker()) && provider.sourceName().equals(quote.source())
                && quote.instrument() != null && quote.instrument().isValid()
                && (quote.instrument().isBond()
                        ? quote.bondPrice() != null && quote.bondPrice().isValid() && quote.price() != null
                                && quote.bondPrice().dirtyPrice().compareTo(quote.price()) == 0
                        : quote.bondPrice() == null)
                && quote.price() != null && quote.price().signum() > 0 && quote.price().compareTo(MAX_PRICE) <= 0
                && quote.price().stripTrailingZeros().scale() <= 8
                && quote.currency() != null && quote.currency().matches("[A-Z]{3}")
                && quote.quotedAt() != null && !quote.quotedAt().isAfter(capturedAt)
                && !quote.quotedAt().isBefore(capturedAt.minus(freshness.maxAge()));
    }

    public Optional<QuoteDto> getQuote(String ticker) {
        return getQuote(ticker, null);
    }

    public Optional<QuoteDto> getQuote(String ticker, String expectedIsin) {
        var request = MarketCache.digest(ticker, expectedIsin == null ? "" : expectedIsin);
        try {
            return Optional.ofNullable(cache.get(Region.QUOTE, request, ticker, cache.ttl(Region.QUOTE), QuoteDto.class,
                    dto -> eligibleCacheQuote(dto, ticker, expectedIsin),
                    dto -> MarketCache.listing(dto.source(), dto.instrument()),
                    () -> readQuote(ticker, expectedIsin).orElse(null)));
        } catch (ExternalSourceUnavailableException busy) {
            return archivedQuote(ticker, expectedIsin, Optional.empty());
        }
    }

    public void invalidateQuote(String ticker) {
        cache.invalidateQuote(ticker);
    }

    private boolean eligibleCacheQuote(QuoteDto dto, String ticker, String expectedIsin) {
        if (dto.cached() || dto.freshness() != QuoteFreshness.FRESH || dto.instrument() == null
                || !dto.instrument().isValid() || dto.capturedAt() == null || dto.quotedAt() == null
                || dto.quotedAt().isBefore(Instant.now().minus(freshness.freshFor()))
                || dto.capturedAt().isAfter(Instant.now())
                || expectedIsin != null && !expectedIsin.equals(dto.instrument().isin())) return false;
        return providers.stream().anyMatch(provider -> provider.isEnabled() && isAdmissible(provider, ticker,
                new Quote(dto.ticker(), dto.price(), dto.currency(), dto.quotedAt(), dto.source(), dto.instrument(), dto.bondPrice()),
                dto.capturedAt()));
    }

    private Optional<QuoteDto> readQuote(String ticker, String expectedIsin) {
        Optional<QuoteObservation> live;
        try {
            live = fetchLiveQuote(ticker, expectedIsin);
        } catch (AmbiguousInstrumentException ambiguity) {
            return Optional.empty();
        }
        live.filter(observed -> !observed.quote().quotedAt().isBefore(Instant.now().minus(freshness.maxAge())))
                .ifPresent(observed -> priceQuoteRepository.insertObservation(observed, false));
        return archivedQuote(ticker, expectedIsin, live);
    }

    private Optional<QuoteDto> archivedQuote(String ticker, String expectedIsin, Optional<QuoteObservation> live) {
        Instant now = Instant.now();
        Instant oldest = now.minus(freshness.maxAge());
        return priceQuoteRepository.findLatestObservation(ticker, oldest, now, false,
                expectedIsin, live.map(QuoteObservation::quote).orElse(null)).map(observed -> {
            boolean cached = live.isEmpty() || !sameQuote(live.get().quote(), observed.quote());
            boolean stale = cached || observed.quote().quotedAt().isBefore(now.minus(freshness.freshFor()));
            return QuoteDto.of(observed, cached, stale ? QuoteFreshness.STALE : QuoteFreshness.FRESH);
        });
    }

    private boolean compatible(Quote a, Quote b) {
        var x = a.instrument();
        var y = b.instrument();
        if (!a.ticker().equals(b.ticker()) || !a.currency().equals(b.currency())) return false;
        if (a.source().equals(b.source())) return x.sameListing(y);
        if (x.isin() == null || !x.isin().equals(y.isin()) || !x.tradingClass().equals(y.tradingClass())
                || !x.kind().equals(y.kind())) return false;
        return priceQuoteRepository.hasVerifiedAlias(a, b);
    }

    private static boolean sameQuote(Quote a, Quote b) {
        return a.quotedAt().truncatedTo(ChronoUnit.MICROS).equals(b.quotedAt())
                && a.source().equals(b.source()) && a.currency().equals(b.currency())
                && a.instrument().sameListing(b.instrument())
                && a.price().compareTo(b.price()) == 0;
    }

    public List<QuoteDto> trackedQuotes(com.mikhail.marketdata.tracking.TrackedUniverseService.Selection selection) {
        var result = new ArrayList<>(getQuotes(selection.unqualified()));
        for (var route : selection.routes()) verifiedQuote(route).ifPresent(result::add);
        return result.stream().collect(java.util.stream.Collectors.toMap(
                        q -> MarketCache.digest(q.ticker(), q.currency(), MarketCache.listing(q.source(), q.instrument())), q -> q,
                        (first, second) -> second.quotedAt().isAfter(first.quotedAt()) ? second : first,
                        java.util.LinkedHashMap::new)).values().stream().toList();
    }

    public Optional<QuoteDto> verifiedQuote(VerifiedListing route) {
        if ("bond".equals(route.kind())) return Optional.empty();
        var request = MarketCache.digest("verified", route.ticker(), route.venue(), route.source(), route.externalId(),
                route.isin(), route.tradingClass(), route.kind(), route.currency());
        try {
            return Optional.ofNullable(cache.get(Region.QUOTE, request, route.ticker(), cache.ttl(Region.QUOTE), QuoteDto.class,
                    dto -> eligibleCacheQuote(dto, route.ticker(), route.isin())
                            && route.matches(dto.source(), dto.currency(), dto.instrument()),
                    dto -> MarketCache.listing(dto.source(), dto.instrument()),
                    () -> readVerifiedQuote(route).orElse(null)));
        } catch (ExternalSourceUnavailableException busy) {
            return archivedVerifiedQuote(route, Optional.empty());
        }
    }

    private Optional<QuoteDto> readVerifiedQuote(VerifiedListing route) {
        var live = fetchVerifiedQuote(route);
        live.ifPresent(obs -> priceQuoteRepository.insertObservation(obs, false));
        return archivedVerifiedQuote(route, live);
    }

    private Optional<QuoteDto> archivedVerifiedQuote(VerifiedListing route, Optional<QuoteObservation> live) {
        var id = new com.mikhail.common.marketdata.InstrumentIdentity(route.externalId(),null,null,route.isin(),route.tradingClass(),route.kind());
        var anchor = new Quote(route.ticker(),null,route.currency(),null,route.source(),id,null);
        var now = Instant.now();
        return priceQuoteRepository.findLatestObservation(route.ticker(),now.minus(freshness.maxAge()),now,false,route.isin(),anchor,false)
                .filter(obs -> route.matches(obs.quote().source(),obs.quote().currency(),obs.quote().instrument()))
                .map(obs -> {
                    boolean cached = live.isEmpty() || !sameQuote(live.get().quote(),obs.quote());
                    return QuoteDto.of(obs,cached,cached || obs.quote().quotedAt().isBefore(now.minus(freshness.freshFor()))
                            ? QuoteFreshness.STALE : QuoteFreshness.FRESH);
                });
    }

    public Optional<InstrumentInfo> getInstrument(String ticker, String expectedIsin) {
        ExternalSourceUnavailableException lastFailure = null;
        for (MarketDataProvider provider : providers) {
            if (!provider.isEnabled()) continue;
            try {
                Optional<InstrumentInfo> found = resilience.execute(
                        provider.sourceName(), () -> provider.findInstrument(ticker, expectedIsin));
                if (found.isPresent() && isAdmissibleInstrument(provider, ticker, expectedIsin, found.get())) {
                    return found;
                }
            } catch (AmbiguousInstrumentException ambiguity) {
                return Optional.empty();
            } catch (ExternalSourceUnavailableException exception) {
                lastFailure = exception;
                log.warn("Источник '{}' недоступен для метаданных {}: {}",
                        provider.sourceName(), ticker, exception.getMessage());
            }
        }
        if (lastFailure != null) throw lastFailure;
        return Optional.empty();
    }

    private static boolean isAdmissibleInstrument(MarketDataProvider provider, String ticker,
                                                  String expectedIsin, InstrumentInfo info) {
        return info != null && ticker.equals(info.ticker()) && provider.sourceName().equals(info.source())
                && info.lotSize() >= 1 && info.currency() != null && info.currency().matches("[A-Z]{3}")
                && info.identity() != null && info.identity().isValid()
                && (expectedIsin == null || expectedIsin.equals(info.isin()) && expectedIsin.equals(info.identity().isin()));
    }

    public List<QuoteDto> getQuotes(Collection<String> tickers) {
        List<QuoteDto> result = new ArrayList<>();
        for (String ticker : tickers) {
            getQuote(ticker).ifPresent(result::add);
        }
        return result;
    }

    public List<QuoteCandleDto> getHistory(String ticker, String isin, LocalDate from, LocalDate to) {
        return getHistory(ticker, isin, from, to, null, false);
    }

    public List<QuoteCandleDto> getHistory(String ticker, String isin, LocalDate from, LocalDate to, VerifiedListing route) {
        return getHistory(ticker, isin, from, to, route, false);
    }

    public List<QuoteCandleDto> getHistory(String ticker, String isin, LocalDate from, LocalDate to,
                                           VerifiedListing route, boolean forceRefresh) {
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        LocalDate cacheableTo = to.isBefore(today) ? to : today.minusDays(1);
        ExternalSourceUnavailableException lastFailure = null;
        if (historyRepository != null && !from.isAfter(cacheableTo)) {
            String listingKey = InstrumentHistoryRepository.listingKey(ticker, isin, route);
            var missing = forceRefresh
                    ? List.of(new InstrumentHistoryRepository.CoverageInterval(from, cacheableTo))
                    : historyRepository.missingRanges(listingKey, from, cacheableTo);
            for (var range : missing) {
                var fetch = fetchRange(ticker, isin, range.from(), range.through(), route, forceRefresh);
                if (fetch.ambiguous()) return List.of();
                if (fetch.failure() != null) lastFailure = fetch.failure();
                var closed = fetch.candles().stream().filter(c -> !c.date().isAfter(cacheableTo)).toList();
                if (!closed.isEmpty() || (fetch.failure() == null && ChronoUnit.DAYS.between(range.from(), range.through()) <= 4
                        && (forceRefresh || historyRepository.hasCandles(listingKey)))) {
                    saveCandles(listingKey, ticker, range.from(), range.through(), closed, forceRefresh);
                }
            }
            var cached = historyRepository.findCandles(listingKey, from, cacheableTo);
            if (!cached.isEmpty()) {
                return cached.stream().map(QuoteCandleDto::from).toList();
            }
            if (forceRefresh && lastFailure != null) throw lastFailure;
        } else {
            var direct = fetchRange(ticker, isin, from, to, route, forceRefresh);
            if (direct.ambiguous()) return List.of();
            if (!direct.candles().isEmpty()) {
                return direct.candles().stream().map(QuoteCandleDto::from).toList();
            }
            lastFailure = direct.failure();
        }
        var bonds = priceQuoteRepository.findBondHistory(ticker, isin, from, to);
        if (!bonds.isEmpty()) return bonds.stream().map(QuoteCandleDto::from).toList();
        if (lastFailure != null) throw lastFailure;
        return List.of();
    }

    private void saveCandles(String listingKey, String ticker, LocalDate from, LocalDate through,
                             List<QuoteCandle> candles, boolean replaceRange) {
        if (transactions != null) {
            transactions.executeWithoutResult(status ->
                    historyRepository.saveCoverageAndCandles(listingKey, ticker, from, through, candles, replaceRange));
        } else {
            historyRepository.saveCoverageAndCandles(listingKey, ticker, from, through, candles, replaceRange);
        }
    }

    private record RangeFetch(List<QuoteCandle> candles, boolean ambiguous, ExternalSourceUnavailableException failure) {}

    private RangeFetch fetchRange(String ticker, String isin, LocalDate from, LocalDate to,
                                  VerifiedListing route, boolean forceRefresh) {
        ExternalSourceUnavailableException lastFailure = null;
        for (MarketDataProvider provider : providers) {
            if (!provider.isEnabled() || route != null && !route.source().equals(provider.sourceName())) continue;
            try {
                List<QuoteCandle> candles = resilience.execute(
                        provider.sourceName(), () -> route == null
                                ? (forceRefresh ? provider.findDailyCandlesFresh(ticker, isin, from, to)
                                        : provider.findDailyCandles(ticker, isin, from, to))
                                : (forceRefresh ? provider.findVerifiedCandlesFresh(route, from, to)
                                        : provider.findVerifiedCandles(route, from, to)));
                var byDay = new TreeMap<LocalDate, QuoteCandle>();
                var ambiguousDays = new HashSet<LocalDate>();
                for (var point : candles) {
                    if (route != null && !route.matches(point.source(), point.currency(), point.instrument())) continue;
                    if (point.date() == null || point.date().isBefore(from) || point.date().isAfter(to)
                            || point.valuationPrice() == null || point.valuationPrice().signum() <= 0
                            || point.instrument() == null || !point.instrument().isValid()
                            || isin != null && !isin.equals(point.instrument().isin())) continue;
                    if (byDay.putIfAbsent(point.date(), point) != null) ambiguousDays.add(point.date());
                }
                ambiguousDays.forEach(byDay::remove);
                if (!byDay.isEmpty()) return new RangeFetch(List.copyOf(byDay.values()), false, null);
            } catch (AmbiguousInstrumentException ambiguity) {
                return new RangeFetch(List.of(), true, null);
            } catch (ExternalSourceUnavailableException exception) {
                lastFailure = exception;
                log.warn("Источник '{}' недоступен для истории {}: {}",
                        provider.sourceName(), ticker, exception.getMessage());
            }
        }
        return new RangeFetch(List.of(), false, lastFailure);
    }
}
