package com.mikhail.marketdata.service;

import com.mikhail.common.marketdata.AmbiguousInstrumentException;
import com.mikhail.common.marketdata.MarketDataProvider;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.marketdata.cache.MarketCache;
import com.mikhail.marketdata.cache.MarketCache.Region;
import com.mikhail.marketdata.config.QuoteFreshnessProperties;
import com.mikhail.marketdata.repository.PriceQuoteRepository;
import com.mikhail.marketdata.resilience.ExternalSourceUnavailableException;
import com.mikhail.marketdata.resilience.ResilienceExecutor;
import com.mikhail.marketdata.web.dto.QuoteCandleDto;
import com.mikhail.marketdata.web.dto.QuoteDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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

    public QuoteService(
            List<MarketDataProvider> providers,
            ResilienceExecutor resilience,
            PriceQuoteRepository priceQuoteRepository, QuoteFreshnessProperties freshness, MarketCache cache) {
        this.providers = providers;
        this.resilience = resilience;
        this.priceQuoteRepository = priceQuoteRepository;
        this.freshness = freshness;
        this.cache = cache;
    }

    /** Наблюдение внешнего источника (без fallback); время получения фиксируется после ответа. */
    public Optional<QuoteObservation> fetchLiveQuote(String ticker) {
        return fetchLiveQuote(ticker, null);
    }

    private Optional<QuoteObservation> fetchLiveQuote(String ticker, String expectedIsin) {
        QuoteObservation latest = null;
        for (MarketDataProvider provider : providers) {
            if (!provider.isEnabled()) {
                continue;
            }
            try {
                Optional<Quote> quote = resilience.execute(
                        provider.sourceName(), () -> provider.findQuote(ticker, expectedIsin));
                Instant capturedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                if (quote.isPresent() && isAdmissible(provider, ticker, quote.get(), capturedAt)) {
                    Quote candidate = quote.get();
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

    private static boolean compatible(Quote a, Quote b) {
        var x = a.instrument();
        var y = b.instrument();
        return a.currency().equals(b.currency()) && x.isin() != null && x.isin().equals(y.isin())
                && x.tradingClass().equals(y.tradingClass()) && x.kind().equals(y.kind());
    }

    private static boolean sameQuote(Quote a, Quote b) {
        return a.quotedAt().truncatedTo(ChronoUnit.MICROS).equals(b.quotedAt())
                && a.source().equals(b.source()) && a.currency().equals(b.currency())
                && a.instrument().sameListing(b.instrument())
                && a.price().compareTo(b.price()) == 0;
    }

    public List<QuoteDto> getQuotes(Collection<String> tickers) {
        List<QuoteDto> result = new ArrayList<>();
        for (String ticker : tickers) {
            getQuote(ticker).ifPresent(result::add);
        }
        return result;
    }

    public List<QuoteCandleDto> getHistory(String ticker, String isin, LocalDate from, LocalDate to) {
        ExternalSourceUnavailableException lastFailure = null;
        for (MarketDataProvider provider : providers) {
            if (!provider.isEnabled()) {
                continue;
            }
            try {
                List<QuoteCandle> candles = resilience.execute(
                        provider.sourceName(), () -> provider.findDailyCandles(ticker, isin, from, to));
                var byDay = new TreeMap<LocalDate, QuoteCandle>();
                var ambiguousDays = new HashSet<LocalDate>();
                for (var point : candles) {
                    if (point.date() == null || point.date().isBefore(from) || point.date().isAfter(to)
                            || point.valuationPrice() == null || point.valuationPrice().signum() <= 0
                            || point.instrument() == null || !point.instrument().isValid()
                            || isin != null && !isin.equals(point.instrument().isin())) continue;
                    if (byDay.putIfAbsent(point.date(), point) != null) ambiguousDays.add(point.date());
                }
                ambiguousDays.forEach(byDay::remove);
                if (!byDay.isEmpty()) return byDay.values().stream().map(QuoteCandleDto::from).toList();
            } catch (AmbiguousInstrumentException ambiguity) {
                return List.of();
            } catch (ExternalSourceUnavailableException exception) {
                lastFailure = exception;
                log.warn("Источник '{}' недоступен для истории {}: {}",
                        provider.sourceName(), ticker, exception.getMessage());
            }
        }
        var bonds = priceQuoteRepository.findBondHistory(ticker, isin, from, to);
        if (!bonds.isEmpty()) return bonds.stream().map(QuoteCandleDto::from).toList();
        if (lastFailure != null) throw lastFailure;
        return List.of();
    }
}
