package com.mikhail.common.marketdata;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Источник рыночных данных: котировки, справки по инструментам, исторические свечи.
 * Реализации находятся в market-data-service (T-Invest API, MOEX ISS и т.д.),
 * потребители в других сервисах видят только этот интерфейс.
 */
public interface MarketDataProvider {

    /** Имя источника для логов, поля {@code source} в котировке и circuit breaker'а. */
    String sourceName();

    /** Последняя цена по тикеру; {@link Optional#empty()}, если тикер не найден у источника. */
    Optional<Quote> findQuote(String ticker);

    default Optional<Quote> findQuote(String ticker, String expectedIsin) {
        return findQuote(ticker).filter(quote -> expectedIsin == null
                || quote.instrument() != null && expectedIsin.equals(quote.instrument().isin()));
    }

    default Optional<Quote> findVerifiedQuote(VerifiedListing route) {
        return findQuote(route.ticker(), route.isin()).filter(q -> route.matches(q.source(),q.currency(),q.instrument()));
    }

    /** Справка по инструменту (наименование, ISIN, валюта, лот); пусто, если не найден. */
    Optional<InstrumentInfo> findInstrument(String ticker);

    /** Справка по инструменту с проверкой ожидаемого ISIN, если он задан. */
    default Optional<InstrumentInfo> findInstrument(String ticker, String expectedIsin) {
        return findInstrument(ticker).filter(info -> expectedIsin == null
                || info.identity() != null && expectedIsin.equals(info.identity().isin()));
    }

    /** Источник включён (например, у T-Invest не задан токен) — такие источники пропускаются. */
    default boolean isEnabled() {
        return true;
    }

    /** Исторические дневные свечи за период [from, to] включительно. */
    default List<QuoteCandle> findDailyCandles(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        return List.of();
    }

    default List<QuoteCandle> findVerifiedCandles(VerifiedListing route, LocalDate from, LocalDate to) {
        return findDailyCandles(route.ticker(),route.isin(),from,to).stream()
                .filter(p -> route.matches(p.source(),p.currency(),p.instrument())).toList();
    }

    /** Непосредственное чтение дневных свечей у провайдера в обход кэша. */
    default List<QuoteCandle> findDailyCandlesFresh(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        return findDailyCandles(ticker, expectedIsin, from, to);
    }

    default List<QuoteCandle> findVerifiedCandlesFresh(VerifiedListing route, LocalDate from, LocalDate to) {
        return findVerifiedCandles(route, from, to);
    }

    /** Котировки для нескольких тикеров; тикеры без данных просто отсутствуют в результате. */
    default List<Quote> findQuotes(Collection<String> tickers) {
        return tickers.stream()
                .map(this::findQuote)
                .flatMap(Optional::stream)
                .toList();
    }
}
