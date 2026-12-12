package com.mikhail.marketdata.provider;

import com.mikhail.common.marketdata.VerifiedListing;

import com.mikhail.common.marketdata.AmbiguousInstrumentException;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.MarketDataProvider;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.marketdata.cache.CachedCandles;
import com.mikhail.marketdata.cache.CachedInstruments;
import com.mikhail.marketdata.config.TInvestProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Провайдер T-Invest API (Т-Банк) через официальный REST-прокси:
 * {@code POST /tinkoff.public.invest.api.contract.v1.<Service>/<Method>} с Bearer-токеном.
 * Провайдер создаётся только при непустом токене (см. {@link TInvestProperties#enabled()}).
 */
@Component
@Order(1)
public class TInvestMarketDataProvider implements MarketDataProvider {

    public static final String SOURCE_NAME = "t-invest";

    private static final Logger log = LoggerFactory.getLogger(TInvestMarketDataProvider.class);
    private static final String SERVICE_PREFIX = "tinkoff.public.invest.api.contract.v1.";
    private static final String CANDLE_INTERVAL_DAY = "CANDLE_INTERVAL_DAY";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final TInvestProperties properties;
    private final CachedInstruments instruments;
    private final CachedCandles candlesCache;
    private static final ZoneId MARKET_ZONE = ZoneId.of("Europe/Moscow");

    public TInvestMarketDataProvider(
            RestClient tInvestRestClient,
            ObjectMapper objectMapper,
            TInvestProperties properties, CachedInstruments instruments, CachedCandles candlesCache) {
        this.restClient = tInvestRestClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.instruments = instruments;
        this.candlesCache = candlesCache;
    }

    @Override
    public String sourceName() {
        return SOURCE_NAME;
    }

    @Override
    public boolean isEnabled() {
        return properties.enabled();
    }

    @Override
    public Optional<Quote> findQuote(String ticker) {
        return findQuote(ticker, null);
    }

    @Override
    public Optional<Quote> findQuote(String ticker, String expectedIsin) {
        return quote(ticker, resolve(ticker, expectedIsin, null));
    }

    @Override public Optional<Quote> findVerifiedQuote(VerifiedListing route) {
        return quote(route.ticker(), resolve(route.ticker(), route.isin(), route))
                .filter(q -> route.matches(q.source(), q.currency(), q.instrument()));
    }

    private Optional<Quote> quote(String ticker, Optional<Resolved> resolved) {
        var selected = resolved.orElse(null);
        if (selected == null) return Optional.empty();
        var info = selected.info();
        var identity = info.identity();
        JsonNode prices = post("MarketDataService/GetLastPrices",
                "{\"instrumentId\":[\"" + identity.instrumentUid() + "\"]}")
                .map(response -> response.get("lastPrices")).orElse(null);
        if (prices == null || !prices.isArray()) return Optional.empty();
        JsonNode match = null;
        for (JsonNode candidate : prices) {
            if (!identity.instrumentUid().equals(text(candidate, "instrumentUid"))) continue;
            if (match != null) return Optional.empty();
            String figi = text(candidate, "figi");
            if (figi != null && identity.figi() != null && !figi.equals(identity.figi())) return Optional.empty();
            match = candidate;
        }
        if (match == null || !match.hasNonNull("time")) return Optional.empty();
        BigDecimal price = quotation(match.get("price"));
        if (price == null || price.signum() <= 0) return Optional.empty();
        try {
            var quotedAt = Instant.parse(match.path("time").asText());
            // The card does not date the nominal or accrued interest; retrieval time is not evidence.
            if (identity.isBond()) return Optional.empty();
            return Optional.of(new Quote(ticker, price, info.currency(), quotedAt, SOURCE_NAME, identity, null));
        } catch (DateTimeParseException invalidTime) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<InstrumentInfo> findInstrument(String ticker) {
        return findInstrument(ticker, null);
    }

    @Override
    public Optional<InstrumentInfo> findInstrument(String ticker, String expectedIsin) {
        try {
            return instrument(ticker, expectedIsin);
        } catch (AmbiguousInstrumentException ambiguity) {
            return Optional.empty();
        }
    }

    private Optional<InstrumentInfo> instrument(String ticker, String isin) {
        return instruments.find(SOURCE_NAME, ticker, isin, () -> resolve(ticker, isin).map(Resolved::info));
    }

    @Override
    public List<QuoteCandle> findDailyCandles(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        var info = instrument(ticker, expectedIsin).orElse(null);
        return info == null || info.identity().isBond() ? List.of()
                : candlesCache.daily(info, from, to, () -> daily(info, from, to));
    }

    @Override
    public List<QuoteCandle> findVerifiedCandles(VerifiedListing route, LocalDate from, LocalDate to) {
        var info = resolve(route.ticker(),route.isin(),route).map(Resolved::info)
                .filter(found -> route.matches(SOURCE_NAME,found.currency(),found.identity())).orElse(null);
        return info == null || info.identity().isBond() ? List.of()
                : candlesCache.daily(info,from,to,()->daily(info,from,to));
    }

    @Override
    public List<QuoteCandle> findDailyCandlesFresh(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        var info = resolve(ticker, expectedIsin).map(Resolved::info).orElse(null);
        return info == null || info.identity().isBond() ? List.of() : daily(info, from, to);
    }

    @Override
    public List<QuoteCandle> findVerifiedCandlesFresh(VerifiedListing route, LocalDate from, LocalDate to) {
        var info = resolve(route.ticker(), route.isin(), route).map(Resolved::info)
                .filter(found -> route.matches(SOURCE_NAME, found.currency(), found.identity())).orElse(null);
        return info == null || info.identity().isBond() ? List.of() : daily(info, from, to);
    }

    private List<QuoteCandle> daily(InstrumentInfo info, LocalDate from, LocalDate to) {
        String requestBody = "{\"instrumentId\":\"" + info.identity().instrumentUid() + "\","
                + "\"from\":\"" + from.atStartOfDay(ZoneOffset.UTC) + "\","
                + "\"to\":\"" + to.plusDays(1).atStartOfDay(ZoneOffset.UTC) + "\","
                + "\"interval\":\"" + CANDLE_INTERVAL_DAY + "\"}";
        Optional<JsonNode> response = post("MarketDataService/GetCandles", requestBody);
        if (response.isEmpty()) {
            return List.of();
        }
        String priceCurrency = normalizedCurrency(response.get(), "priceCurrency");
        if (!info.currency().equals(priceCurrency)) return List.of();
        JsonNode candles = response.get().get("candles");
        if (candles == null || !candles.isArray()) {
            return List.of();
        }
        List<QuoteCandle> result = new ArrayList<>();
        for (JsonNode candle : candles) {
            if (!candle.path("isComplete").asBoolean(false)) continue;
            BigDecimal open = quotation(candle.get("open"));
            BigDecimal high = quotation(candle.get("high"));
            BigDecimal low = quotation(candle.get("low"));
            BigDecimal close = quotation(candle.get("close"));
            if (open == null || high == null || low == null || close == null) {
                continue;
            }
            Instant timestamp;
            try {
                timestamp = Instant.parse(candle.path("time").asText());
            } catch (java.time.format.DateTimeParseException invalidTime) {
                continue;
            }
            if (timestamp.isAfter(Instant.now())) continue;
            LocalDate date = timestamp.atZone(ZoneOffset.UTC).toLocalDate();
            if (date.isBefore(from) || date.isAfter(to)) continue;
            Long volume = candle.hasNonNull("volume") ? candle.get("volume").asLong() : null;
            result.add(new QuoteCandle(date, open, high, low, close, volume,
                    priceCurrency, SOURCE_NAME, info.identity(), null, null));
        }
        return result;
    }

    private record Resolved(InstrumentInfo info, JsonNode card) {}

    private Optional<Resolved> resolve(String ticker, String expectedIsin) { return resolve(ticker, expectedIsin, null); }

    private Optional<Resolved> resolve(String ticker, String expectedIsin, VerifiedListing route) {
        JsonNode choices = post("InstrumentsService/FindInstrument",
                "{\"query\":\"" + ticker + "\",\"apiTradeAvailableFlag\":true}")
                .map(response -> response.get("instruments")).orElse(null);
        if (choices == null || !choices.isArray()) return Optional.empty();
        JsonNode selected = null;
        for (JsonNode candidate : choices) {
            if (!ticker.equals(text(candidate, "ticker"))
                    || expectedIsin != null && !expectedIsin.equals(text(candidate, "isin"))) continue;
            if (route != null && (!route.externalId().equals(text(candidate,"uid"))
                    || !route.tradingClass().equals(text(candidate,"classCode")))) continue;
            if (selected != null) throw new AmbiguousInstrumentException(ticker);
            selected = candidate;
        }
        if (selected == null) return Optional.empty();
        String uid = text(selected, "uid");
        String tradingClass = text(selected, "classCode");
        String kind = text(selected, "instrumentType");
        if (uid == null || !uid.matches("[A-Za-z0-9._-]{1,80}") || tradingClass == null
                || !("share".equals(kind) || "etf".equals(kind) || "bond".equals(kind))) return Optional.empty();
        boolean bond = "bond".equals(kind);
        JsonNode card = post("InstrumentsService/" + (bond ? "BondBy" : "GetInstrumentBy"),
                "{\"idType\":\"INSTRUMENT_ID_TYPE_UID\",\"id\":\"" + uid + "\"}")
                .map(response -> response.get("instrument")).orElse(null);
        if (card == null || !uid.equals(text(card, "uid")) || !ticker.equals(text(card, "ticker"))
                || !tradingClass.equals(text(card, "classCode"))
                || (!bond && !kind.equals(text(card, "instrumentType")))) return Optional.empty();
        String isin = text(card, "isin");
        String expectedFigi = text(selected, "figi");
        String figi = text(card, "figi");
        String candidateIsin = text(selected, "isin");
        String currency = normalizedCurrency(card, "currency");
        int lot = card.path("lot").asInt(0);
        var identity = new InstrumentIdentity(uid, uid, figi, isin, tradingClass, kind);
        if (!identity.isValid() || currency == null || lot < 1 || (bond && isin == null)
                || expectedIsin != null && !expectedIsin.equals(isin)
                || candidateIsin != null && !candidateIsin.equals(isin)
                || expectedFigi != null && !expectedFigi.equals(figi)) return Optional.empty();
        return Optional.of(new Resolved(new InstrumentInfo(ticker, text(card, "name"), isin, currency,
                lot, SOURCE_NAME, identity), card));
    }

    private static String text(JsonNode node, String name) {
        String value = node.path(name).asText("");
        return value.isBlank() ? null : value;
    }

    private static String normalizedCurrency(JsonNode node, String field) {
        String value = text(node, field);
        return value != null && value.matches("[A-Za-z]{3}") ? value.toUpperCase(Locale.ROOT) : null;
    }

    private BigDecimal money(JsonNode node, String currency) {
        return node != null && currency.equals(normalizedCurrency(node, "currency")) ? quotation(node) : null;
    }

    private Optional<JsonNode> post(String method, String requestBody) {
        try {
            String response = restClient.post()
                    .uri(SERVICE_PREFIX + method)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(String.class);
            return Optional.of(objectMapper.readTree(response));
        } catch (HttpClientErrorException.NotFound exception) {
            return Optional.empty();
        } catch (HttpClientErrorException exception) {
            log.warn("T-Invest API: {} {} — {}", exception.getStatusCode().value(), method,
                    exception.getResponseBodyAsString());
            return Optional.empty();
        }
    }

    private BigDecimal quotation(JsonNode quotation) {
        if (quotation == null || !quotation.isObject()) return null;
        try {
            // В protobuf JSON неуказанные units/nano означают ноль, но отсутствующее сообщение — нет.
            long units = quotation.has("units") ? Long.parseLong(quotation.path("units").asText()) : 0L;
            int nano = quotation.has("nano") ? Integer.parseInt(quotation.path("nano").asText()) : 0;
            if (nano < -999_999_999 || nano > 999_999_999 || units > 0 && nano < 0 || units < 0 && nano > 0) return null;
            return BigDecimal.valueOf(units).add(BigDecimal.valueOf(nano, 9));
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
}
