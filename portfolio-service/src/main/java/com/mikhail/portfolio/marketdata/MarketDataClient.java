package com.mikhail.portfolio.marketdata;

import com.mikhail.common.marketdata.VerifiedListing;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;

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
    private static final Duration MCFTR_READ_TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal MAX_AUDIT_PRICE = new BigDecimal("999999999999.99999999");
    private static final BigDecimal MIN_AUDIT_PRICE = new BigDecimal("0.00000001");
    private static final Instant MIN_AUDIT_INSTANT = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_AUDIT_INSTANT = Instant.parse("9999-12-31T23:59:59Z");

    private final RestClient restClient;
    private final RestClient mcftrRestClient;
    private final boolean configured;

    public MarketDataClient(RestClient.Builder restClientBuilder,
                            @Value("${app.market-data.base-url:}") String baseUrl) {
        this.configured = baseUrl != null && !baseUrl.isBlank();
        String targetUrl = configured ? baseUrl : "http://localhost";
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(READ_TIMEOUT);
        SimpleClientHttpRequestFactory mcftrRequestFactory = new SimpleClientHttpRequestFactory();
        mcftrRequestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        mcftrRequestFactory.setReadTimeout(MCFTR_READ_TIMEOUT);
        this.mcftrRestClient = restClientBuilder.clone()
                .baseUrl(targetUrl)
                .requestFactory(mcftrRequestFactory)
                .build();
        this.restClient = restClientBuilder
                .baseUrl(targetUrl)
                .requestFactory(requestFactory)
                .build();
    }

    public com.mikhail.common.marketdata.McftrReference mcftrReference() {
        if (!configured) return com.mikhail.common.marketdata.McftrReference.unavailable();
        try {
            var value = mcftrRestClient.get().uri("/internal/market-reference/mcftr").retrieve()
                    .body(com.mikhail.common.marketdata.McftrReference.class);
            if (value == null || !value.available() || value.close() == null || value.date() == null
                    || !com.mikhail.common.marketdata.McftrReference.SOURCE.equals(value.source())) {
                return com.mikhail.common.marketdata.McftrReference.unavailable();
            }
            return value;
        } catch (RestClientException unavailable) {
            return com.mikhail.common.marketdata.McftrReference.unavailable();
        }
    }

    public com.mikhail.common.marketdata.McftrHistory mcftrHistory(LocalDate from, LocalDate through) {
        return mcftrHistory(from, through, false);
    }

    public com.mikhail.common.marketdata.McftrHistory mcftrHistory(LocalDate from, LocalDate through, boolean forceRefresh) {
        if (!configured || from == null || through == null || from.isAfter(through)) {
            return com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven");
        }
        try {
            var value = mcftrRestClient.get()
                    .uri("/internal/market-reference/mcftr/history?from={from}&through={through}&forceRefresh={forceRefresh}",
                            from, through, forceRefresh)
                    .retrieve()
                    .body(com.mikhail.common.marketdata.McftrHistory.class);
            if (value == null || !value.available()
                    || !com.mikhail.common.marketdata.McftrHistory.SERIES.equals(value.series())
                    || !com.mikhail.common.marketdata.McftrHistory.BOARD.equals(value.board())
                    || !com.mikhail.common.marketdata.McftrHistory.CURRENCY.equals(value.currency())
                    || value.coveredFrom() == null || value.coveredThrough() == null
                    || value.coveredFrom().isAfter(from) || value.coveredThrough().isBefore(through)
                    || value.points() == null) {
                return com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven");
            }
            for (var point : value.points()) {
                if (point == null || point.date() == null || point.close() == null || point.close().isBlank()) {
                    return com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven");
                }
                if (new BigDecimal(point.close()).signum() <= 0) {
                    return com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven");
                }
            }
            return value;
        } catch (RestClientException | NumberFormatException unavailable) {
            return com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven");
        }
    }

    public com.mikhail.common.marketdata.BondCouponSchedule bondCoupons(String isin, LocalDate from, LocalDate through) {
        if (isin == null || !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")
                || from == null || through == null || from.isAfter(through)) {
            return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                    isin, "moex-iss", from, through, "invalid_request");
        }
        if (!configured) {
            return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                    isin, "moex-iss", from, through, "market_data_unavailable");
        }
        try {
            var value = restClient.get()
                    .uri("/internal/bonds/{isin}/coupons?from={from}&till={through}", isin, from, through)
                    .retrieve()
                    .body(com.mikhail.common.marketdata.BondCouponSchedule.class);
            if (value == null || !isin.equals(value.isin()) || !"moex-iss".equals(value.source())) {
                return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                        isin, "moex-iss", from, through, "invalid_response");
            }
            if (com.mikhail.common.marketdata.BondCouponSchedule.STATUS_UNAVAILABLE.equals(value.status())) {
                return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                        isin, "moex-iss", from, through,
                        value.reason() == null || value.reason().isBlank() ? "moex_unavailable" : value.reason());
            }
            if (com.mikhail.common.marketdata.BondCouponSchedule.STATUS_NOT_FOUND.equals(value.status())) {
                return com.mikhail.common.marketdata.BondCouponSchedule.notFound(isin, "moex-iss", from, through);
            }
            if ((!com.mikhail.common.marketdata.BondCouponSchedule.STATUS_AVAILABLE.equals(value.status())
                    && !com.mikhail.common.marketdata.BondCouponSchedule.STATUS_PARTIAL.equals(value.status()))
                    || value.coveredFrom() == null || value.coveredThrough() == null
                    || value.coveredFrom().isAfter(from) || value.coveredThrough().isBefore(through)) {
                return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                        isin, "moex-iss", from, through, "invalid_response");
            }
            for (var coupon : value.coupons()) {
                if (coupon == null || !isin.equals(coupon.isin()) || coupon.couponDate() == null
                        || coupon.couponDate().isBefore(from) || coupon.couponDate().isAfter(through)) {
                    return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                            isin, "moex-iss", from, through, "invalid_response");
                }
                if (coupon.amountPerBond() != null && new BigDecimal(coupon.amountPerBond()).signum() < 0) {
                    return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                            isin, "moex-iss", from, through, "invalid_response");
                }
                if (coupon.currency() != null && !coupon.currency().matches("[A-Z]{3}")) {
                    return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                            isin, "moex-iss", from, through, "invalid_response");
                }
            }
            return value;
        } catch (RestClientException | NumberFormatException unavailable) {
            return com.mikhail.common.marketdata.BondCouponSchedule.unavailable(
                    isin, "moex-iss", from, through, "market_data_unavailable");
        }
    }

    public List<FxRate> exchangeRates(Set<LocalDate> dates, Set<Currency> currencies) {
        if (!configured || dates.isEmpty() || currencies.isEmpty()) return List.of();
        try {
            var rates = restClient.post().uri("/internal/fx")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(new FxRequest(dates, currencies)).retrieve().body(FxRate[].class);
            return rates == null ? List.of() : java.util.Arrays.stream(rates).filter(java.util.Objects::nonNull).toList();
        } catch (RestClientException unavailable) {
            return List.of();
        }
    }

    private record FxRequest(Set<LocalDate> dates, Set<Currency> currencies) {}

    public boolean isConfigured() {
        return configured;
    }

    /** Политика возраста принадлежит market-data; незнакомый/старый контракт не считаем рыночным. */
    private static org.springframework.util.MultiValueMap<String,String> params(VerifiedListing route) {
        var values = new org.springframework.util.LinkedMultiValueMap<String,String>();
        values.add("isin",route.isin()); values.add("source",route.source()); values.add("venue",route.venue());
        values.add("externalId",route.externalId()); values.add("tradingClass",route.tradingClass());
        values.add("kind",route.kind()); values.add("currency",route.currency());
        return values;
    }

    public Optional<CurrentQuote> currentQuote(VerifiedListing route) {
        String ticker = route.ticker();
        String expectedIsin = route.isin();
        if (!configured) return Optional.empty();
        try {
            QuoteResponse response = restClient.get()
                    .uri(uri -> uri.path("/api/quotes/{ticker}")
                            .queryParams(params(route)).build(ticker))
                    .retrieve()
                    .body(QuoteResponse.class);
            if (response == null || !ticker.equals(response.ticker()) || response.cached() == null
                    || (response.freshness() != QuoteFreshness.FRESH && response.freshness() != QuoteFreshness.STALE)
                    || (response.cached() && response.freshness() == QuoteFreshness.FRESH)
                    || !auditableTime(response.capturedAt())
                    || response.currency() == null || !response.currency().matches("[A-Z]{3}")
                    || response.source() == null || response.source().isBlank() || response.source().length() > 50
                    || InMemoryMarketDataProvider.SOURCE.equals(response.source())
                    || !auditablePrice(response.price()) || !auditableTime(response.quotedAt())
                    || response.quotedAt().isAfter(response.capturedAt())
                    || response.capturedAt().isAfter(Instant.now().plusSeconds(5))
                    || !validIdentityAndUnit(response, expectedIsin)) {
                return Optional.empty();
            }
            var quote = new Quote(ticker, response.price(), response.currency(), response.quotedAt(), response.source(),
                    response.instrument(), response.bondPrice());
            return Optional.of(new CurrentQuote(new QuoteObservation(quote, response.capturedAt()), response.freshness()));
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }

    private static boolean validIdentityAndUnit(QuoteResponse quote, String expectedIsin) {
        var identity = quote.instrument();
        if (identity == null || !identity.isValid() || expectedIsin != null && !expectedIsin.equals(identity.isin())) {
            return false;
        }
        if (!identity.isBond()) return quote.bondPrice() == null;
        // В legacy-позиции совпадение тикера и валюты не доказывает выпуск облигации.
        if (expectedIsin == null || quote.bondPrice() == null || !quote.bondPrice().isValid()) return false;
        var date = quote.bondPrice().marketDate();
        var marketZone = ZoneId.of("Europe/Moscow");
        return date.equals(quote.quotedAt().atZone(marketZone).toLocalDate())
                && date.equals(quote.capturedAt().atZone(marketZone).toLocalDate())
                && quote.price().compareTo(quote.bondPrice().dirtyPrice()) == 0;
    }

    private static boolean auditablePrice(BigDecimal price) {
        return price != null && price.compareTo(MIN_AUDIT_PRICE) >= 0 && price.compareTo(MAX_AUDIT_PRICE) <= 0
                && price.stripTrailingZeros().scale() <= 8;
    }

    private static boolean auditableTime(Instant instant) {
        return instant != null && !instant.isBefore(MIN_AUDIT_INSTANT) && !instant.isAfter(MAX_AUDIT_INSTANT);
    }

    private record QuoteResponse(String ticker, BigDecimal price, String currency, Instant quotedAt, String source,
                                 Boolean cached, Instant capturedAt, QuoteFreshness freshness,
                                 InstrumentIdentity instrument, BondPrice bondPrice) {}

    public record CurrentQuote(QuoteObservation observation, QuoteFreshness freshness) {}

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
    public Optional<List<MarketDataCandle>> history(VerifiedListing route, LocalDate from, LocalDate to) {
        return history(route.ticker(), from, to, params(route));
    }

    /** Issue-bound series; no ticker-only lookup for a ledger valuation. */
    public Optional<List<MarketDataCandle>> issueHistory(String ticker, String isin, LocalDate from, LocalDate to) {
        return issueHistory(ticker, isin, from, to, false);
    }

    public Optional<List<MarketDataCandle>> issueHistory(String ticker, String isin, LocalDate from, LocalDate to, boolean forceRefresh) {
        if (isin == null || !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) return Optional.empty();
        var query = new org.springframework.util.LinkedMultiValueMap<String,String>();
        query.add("isin", isin);
        if (forceRefresh) query.add("forceRefresh", "true");
        return history(ticker, from, to, query);
    }

    /**
     * Подтверждённые метаданные инструмента (лотность, валюта, ISIN, kind) для расчёта лотов.
     * Пустой Optional — инструмент или метаданные не подтверждены (404).
     */
    public Optional<InstrumentInfo> instrumentInfo(String ticker, String expectedIsin) {
        if (!configured) {
            throw new MarketDataUnavailableException("app.market-data.base-url не задан");
        }
        if (ticker == null || ticker.isBlank()) {
            return Optional.empty();
        }
        String normalized = ticker.trim().toUpperCase(java.util.Locale.ROOT);
        if (expectedIsin != null && !expectedIsin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) {
            return Optional.empty();
        }
        try {
            InstrumentInfo body = restClient.get()
                    .uri(uri -> {
                        var builder = uri.path("/api/instruments/{ticker}");
                        if (expectedIsin != null) builder.queryParam("isin", expectedIsin);
                        return builder.build(normalized);
                    })
                    .retrieve()
                    .body(InstrumentInfo.class);
            if (body == null || !normalized.equals(body.ticker()) || body.lotSize() < 1
                    || body.currency() == null || !body.currency().matches("[A-Z]{3}")
                    || body.identity() == null || !body.identity().isValid()
                    || body.source() == null || body.source().isBlank()
                    || InMemoryMarketDataProvider.SOURCE.equals(body.source())
                    || (expectedIsin != null && (!expectedIsin.equals(body.isin())
                            || !expectedIsin.equals(body.identity().isin())))) {
                return Optional.empty();
            }
            return Optional.of(body);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }

    private Optional<List<MarketDataCandle>> history(String ticker, LocalDate from, LocalDate to,
            org.springframework.util.MultiValueMap<String,String> query) {
        if (!configured) {
            throw new MarketDataUnavailableException("app.market-data.base-url не задан");
        }
        try {
            MarketDataCandle[] body = restClient.get()
                    .uri(uri -> uri.path("/api/quotes/{ticker}/history").queryParam("from", from).queryParam("to", to)
                            .queryParams(query).build(ticker))
                    .retrieve()
                    .body(MarketDataCandle[].class);
            return body == null ? Optional.empty() : Optional.of(java.util.Arrays.stream(body).filter(java.util.Objects::nonNull).toList());
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new MarketDataUnavailableException("market-data-service недоступен", e);
        }
    }
}
