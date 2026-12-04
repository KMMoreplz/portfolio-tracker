package com.mikhail.portfolio.marketdata;

import com.mikhail.common.marketdata.Quote;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Клиент market-data-service: текущие котировки, дивиденды и история по тикеру.
 *
 * Адрес задаётся свойством {@code app.market-data.base-url}; пустой адрес —
 * интеграция не настроена. Для текущей котировки это пустой результат;
 * дивиденды и история сигнализируют о недоступности через {@link MarketDataUnavailableException}.
 * Таймауты короткие: недоступный источник не должен подвешивать ответ API.
 */
@Component
public class MarketDataClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(8);
    private static final BigDecimal MAX_AUDIT_PRICE = new BigDecimal("999999999999.99999999");
    private static final BigDecimal MIN_AUDIT_PRICE = new BigDecimal("0.00000001");
    private static final Instant MIN_AUDIT_INSTANT = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_AUDIT_INSTANT = Instant.parse("9999-12-31T23:59:59Z");

    private final RestClient restClient;
    private final boolean configured;

    public MarketDataClient(RestClient.Builder restClientBuilder,
                            @Value("${app.market-data.base-url:}") String baseUrl) {
        this.configured = baseUrl != null && !baseUrl.isBlank();
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.restClient = restClientBuilder
                .baseUrl(configured ? baseUrl : "http://localhost")
                .requestFactory(requestFactory)
                .build();
    }

    public boolean isConfigured() {
        return configured;
    }

    /** Cached responses are not promoted to market valuations before E3.2 defines their admissible age. */
    public Optional<Quote> currentQuote(String ticker) {
        if (!configured) return Optional.empty();
        try {
            QuoteResponse response = restClient.get()
                    .uri("/api/quotes/{ticker}", ticker)
                    .retrieve()
                    .body(QuoteResponse.class);
            if (response == null || !ticker.equals(response.ticker()) || !Boolean.FALSE.equals(response.cached())
                    || response.currency() == null || !response.currency().matches("[A-Z]{3}")
                    || response.source() == null || response.source().isBlank() || response.source().length() > 50
                    || InMemoryMarketDataProvider.SOURCE.equals(response.source())
                    || !auditablePrice(response.price()) || !auditableTime(response.quotedAt())) {
                return Optional.empty();
            }
            return Optional.of(new Quote(ticker, response.price(), response.currency(), response.quotedAt(), response.source()));
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }

    private static boolean auditablePrice(BigDecimal price) {
        return price != null && price.compareTo(MIN_AUDIT_PRICE) >= 0 && price.compareTo(MAX_AUDIT_PRICE) <= 0
                && price.stripTrailingZeros().scale() <= 8;
    }

    private static boolean auditableTime(Instant instant) {
        return instant != null && !instant.isBefore(MIN_AUDIT_INSTANT) && !instant.isAfter(MAX_AUDIT_INSTANT);
    }

    private record QuoteResponse(String ticker, BigDecimal price, String currency, Instant quotedAt, String source,
                                 Boolean cached) {}

    /**
     * Предстоящие и прошедшие выплаты по тикеру.
     * Пустой Optional — тикер неизвестен источнику (404), это не ошибка доступа.
     */
    public Optional<MarketDataDividends> dividends(String ticker) {
        if (!configured) {
            throw new MarketDataUnavailableException("app.market-data.base-url не задан");
        }
        try {
            MarketDataDividends body = restClient.get()
                    .uri("/api/dividends/{ticker}", ticker)
                    .retrieve()
                    .body(MarketDataDividends.class);
            return Optional.ofNullable(body);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }

    /**
     * Дневные свечи по тикеру за период.
     * Пустой Optional — у тикера нет истории (404), это не ошибка доступа.
     */
    public Optional<List<MarketDataCandle>> history(String ticker, LocalDate from, LocalDate to) {
        if (!configured) {
            throw new MarketDataUnavailableException("app.market-data.base-url не задан");
        }
        try {
            MarketDataCandle[] body = restClient.get()
                    .uri("/api/quotes/{ticker}/history?from={from}&to={to}", ticker, from, to)
                    .retrieve()
                    .body(MarketDataCandle[].class);
            return body == null ? Optional.empty() : Optional.of(List.of(body));
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }
}
