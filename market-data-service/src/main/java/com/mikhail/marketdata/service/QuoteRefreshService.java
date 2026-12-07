package com.mikhail.marketdata.service;

import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.marketdata.config.QuoteFreshnessProperties;
import com.mikhail.marketdata.config.MarketDataProperties;
import com.mikhail.marketdata.event.PriceChangedEvent;
import com.mikhail.marketdata.event.PriceEventPublisher;
import com.mikhail.marketdata.repository.PriceQuoteRepository;
import com.mikhail.marketdata.repository.TrackedTickerRepository;
import com.mikhail.marketdata.tracking.TrackedUniverseService;
import com.mikhail.marketdata.web.dto.RefreshResultDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Плановое и ручное обновление котировок по всем отслеживаемым бумагам:
 * тикеры из конфигурации + таблицы tracked_tickers + позиций портфеля.
 * Каждая котировка сохраняется в price_quotes, значимое изменение публикуется
 * событием через вебхук.
 */
@Service
public class QuoteRefreshService {

    private static final Logger log = LoggerFactory.getLogger(QuoteRefreshService.class);

    private final MarketDataProperties properties;
    private final QuoteFreshnessProperties freshness;
    private final QuoteService quoteService;
    private final PriceQuoteRepository priceQuoteRepository;
    private final TrackedTickerRepository trackedTickerRepository;
    private final TrackedUniverseService trackedUniverse;
    private final PriceEventPublisher priceEventPublisher;

    public QuoteRefreshService(
            MarketDataProperties properties,
            QuoteFreshnessProperties freshness,
            QuoteService quoteService,
            PriceQuoteRepository priceQuoteRepository,
            TrackedTickerRepository trackedTickerRepository,
            TrackedUniverseService trackedUniverse,
            PriceEventPublisher priceEventPublisher) {
        this.properties = properties;
        this.freshness = freshness;
        this.quoteService = quoteService;
        this.priceQuoteRepository = priceQuoteRepository;
        this.trackedTickerRepository = trackedTickerRepository;
        this.trackedUniverse = trackedUniverse;
        this.priceEventPublisher = priceEventPublisher;
    }

    public RefreshResultDto refreshAll() {
        return refreshAll(trackedUniverse.select());
    }

    public RefreshResultDto refreshAll(TrackedUniverseService.Selection selection) {
        var plain = refreshAll(selection.unqualified());
        var refreshed = new ArrayList<>(plain.refreshed());
        var failed = new ArrayList<>(plain.failed());
        var routeResults = new ArrayList<RefreshResultDto.RouteResult>();
        for (var route : selection.routes()) {
            boolean observed = false;
            try {
                var obs = quoteService.fetchVerifiedQuote(route);
                if (obs.isPresent() && route.matches(obs.get().quote().source(), obs.get().quote().currency(), obs.get().quote().instrument())) {
                    store(obs.get(), false);
                    observed = true;
                }
            } catch (RuntimeException unavailable) {
                log.warn("Не удалось обновить {} через {}: {}", route.ticker(), route.source(), unavailable.getMessage());
            }
            (observed ? refreshed : failed).add(route.ticker());
            routeResults.add(new RefreshResultDto.RouteResult(route, observed));
        }
        return new RefreshResultDto(refreshed.stream().distinct().toList(), failed.stream().distinct().toList(), routeResults);
    }

    public RefreshResultDto refreshAll(List<String> tickers) {
        List<String> refreshed = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String ticker : tickers) {
            try {
                Optional<QuoteObservation> quote = quoteService.fetchLiveQuote(ticker);
                if (quote.isEmpty()) {
                    failed.add(ticker);
                    log.debug("Котировка {} не получена ни одним источником", ticker);
                    continue;
                }
                store(quote.get(), true);
                refreshed.add(ticker);
            } catch (RuntimeException exception) {
                failed.add(ticker);
                log.warn("Не удалось обновить котировку {}: {}", ticker, exception.getMessage());
            }
        }
        log.info("Обновление котировок: {} ок, {} с ошибкой", refreshed.size(), failed.size());
        return new RefreshResultDto(refreshed, failed);
    }

    public TrackedUniverseService.Selection trackedSelection() {
        return trackedUniverse.select();
    }

    /** Добавить тикер в отслеживаемые (идемпотентно). */
    public void track(String ticker) {
        trackedTickerRepository.add(ticker);
    }

    /** Убрать тикер из отслеживаемых; тикеры из конфигурации остаются. */
    public void untrack(String ticker) {
        trackedTickerRepository.delete(ticker);
    }

    private void store(QuoteObservation observation, boolean allowVerifiedAliases) {
        Quote quote = observation.quote();
        var capturedAt = observation.capturedAt();
        // Чтение API сохраняет fallback, но не сдвигает базу сравнения оповещений.
        var previous = priceQuoteRepository.findLatestObservation(quote.ticker(),
                capturedAt.minus(freshness.maxAge()), capturedAt, true, null, quote, allowVerifiedAliases).map(QuoteObservation::quote);
        if (previous.filter(last -> last.quotedAt().isAfter(quote.quotedAt())).isPresent()
                || !priceQuoteRepository.insertObservation(observation, true)) return;
        quoteService.invalidateQuote(quote.ticker());
        if (quote.quotedAt().isBefore(capturedAt.minus(freshness.freshFor()))) return;
        previous.filter(last -> last.currency().equals(quote.currency()))
                .ifPresent(last -> publishIfSignificant(last, quote));
    }

    private void publishIfSignificant(Quote previous, Quote current) {
        BigDecimal changePercent = current.price()
                .subtract(previous.price())
                .multiply(BigDecimal.valueOf(100))
                .divide(previous.price(), 4, RoundingMode.HALF_UP);
        if (changePercent.abs().compareTo(
                BigDecimal.valueOf(properties.events().changeThresholdPercent())) < 0) {
            return;
        }
        priceEventPublisher.publish(new PriceChangedEvent(
                current.ticker(),
                previous.price(),
                current.price(),
                changePercent,
                current.currency(),
                current.quotedAt(),
                current.source()));
    }
}
