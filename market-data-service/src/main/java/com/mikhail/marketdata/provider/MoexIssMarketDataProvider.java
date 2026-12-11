package com.mikhail.marketdata.provider;

import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.MarketDataProvider;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.VerifiedListing;
import com.mikhail.marketdata.cache.CachedCandles;
import com.mikhail.marketdata.cache.CachedInstruments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Провайдер публичного API Московской биржи (ISS): котировки, справка по бумаге
 * и исторические свечи без токена. Используется как основной источник, когда не задан
 * токен T-Invest, и как резервный, когда T-Invest API недоступен.
 */
@Component
@Order(2)
public class MoexIssMarketDataProvider implements MarketDataProvider {

    public static final String SOURCE_NAME = "moex-iss";
    private static final ZoneId MOEX_ZONE = ZoneId.of("Europe/Moscow");

    private static final Logger log = LoggerFactory.getLogger(MoexIssMarketDataProvider.class);

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final CachedInstruments instruments;
    private final CachedCandles candlesCache;

    public MoexIssMarketDataProvider(RestClient moexRestClient, ObjectMapper objectMapper,
                                     CachedInstruments instruments, CachedCandles candlesCache) {
        this.restClient = moexRestClient;
        this.objectMapper = objectMapper;
        this.instruments = instruments;
        this.candlesCache = candlesCache;
    }

    @Override
    public String sourceName() {
        return SOURCE_NAME;
    }

    @Override
    public Optional<Quote> findQuote(String ticker) {
        return findInstrument(ticker).flatMap(this::latestTrade);
    }

    @Override
    public Optional<Quote> findVerifiedQuote(VerifiedListing route) {
        return findVerifiedInstrument(route).flatMap(this::latestTrade);
    }

    @Override
    public List<QuoteCandle> findVerifiedCandles(VerifiedListing route, LocalDate from, LocalDate to) {
        return findVerifiedInstrument(route).map(info -> candlesCache.daily(info, from, to, () -> daily(info, from, to)))
                .orElseGet(List::of);
    }

    @Override
    public List<QuoteCandle> findDailyCandlesFresh(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        var info = loadInstrument(ticker, null)
                .filter(found -> expectedIsin == null || expectedIsin.equals(found.isin()))
                .orElse(null);
        return info == null ? List.of() : daily(info, from, to);
    }

    @Override
    public List<QuoteCandle> findVerifiedCandlesFresh(VerifiedListing route, LocalDate from, LocalDate to) {
        if (!SOURCE_NAME.equals(route.source()) || !"MOEX".equals(route.venue())
                || !route.ticker().equals(route.externalId()) || !route.tradingClass().matches("[A-Z0-9_]{1,32}")) {
            return List.of();
        }
        var info = loadInstrument(route.ticker(), route.tradingClass())
                .filter(found -> route.matches(found.source(), found.currency(), found.identity()))
                .orElse(null);
        return info == null ? List.of() : daily(info, from, to);
    }

    private Optional<InstrumentInfo> findVerifiedInstrument(VerifiedListing route) {
        if (!SOURCE_NAME.equals(route.source()) || !"MOEX".equals(route.venue())
                || !route.ticker().equals(route.externalId()) || !route.tradingClass().matches("[A-Z0-9_]{1,32}")) {
            return Optional.empty();
        }
        return instruments.find(SOURCE_NAME, route.ticker(), route.isin(), route.tradingClass(),
                        () -> loadInstrument(route.ticker(), route.tradingClass()))
                .filter(info -> route.matches(info.source(), info.currency(), info.identity()));
    }

    private Optional<Quote> latestTrade(InstrumentInfo info) {
        if (info.identity().isBond()) {
            return Optional.empty();
        }
        String ticker = info.ticker();
        var identity = info.identity();
        JsonNode trades = get(listingPath(info) + "/trades.json",
                Map.of("iss.only", "trades", "reversed", "1", "limit", "1"))
                .map(response -> response.get("trades")).orElse(null);
        if (trades == null || rows(trades).size() != 1) return Optional.empty();
        var columns = columns(trades);
        var trade = rows(trades).getFirst();
        var price = decimalAt(trade, columns, "PRICE");
        var quotedAt = tradeInstant(trade, columns);
        if (!ticker.equals(textAt(trade, columns, "SECID"))
                || !identity.tradingClass().equals(textAt(trade, columns, "BOARDID"))
                || price == null || quotedAt.isEmpty()) return Optional.empty();
        return Optional.of(new Quote(ticker, price, info.currency(), quotedAt.get(), SOURCE_NAME, identity, null));
    }

    @Override
    public Optional<InstrumentInfo> findInstrument(String ticker) {
        return instruments.find(SOURCE_NAME, ticker, null, () -> loadInstrument(ticker, null));
    }

    @Override
    public List<QuoteCandle> findDailyCandles(String ticker, String expectedIsin, LocalDate from, LocalDate to) {
        var info = findInstrument(ticker).filter(found -> expectedIsin == null || expectedIsin.equals(found.isin())).orElse(null);
        return info == null ? List.of() : candlesCache.daily(info, from, to, () -> daily(info, from, to));
    }

    private List<QuoteCandle> daily(InstrumentInfo info, LocalDate from, LocalDate to) {
        if (info.identity().isBond()) {
            return bondDaily(info, from, to);
        }
        Optional<JsonNode> response = get(
                listingPath(info) + "/candles.json",
                Map.of(
                        "iss.only", "candles",
                        "interval", "24",
                        "from", from.toString(),
                        "till", to.toString()));
        if (response.isEmpty()) {
            return List.of();
        }
        JsonNode candles = response.get().get("candles");
        if (candles == null) {
            return List.of();
        }
        Map<String, Integer> columns = columns(candles);
        List<QuoteCandle> result = new ArrayList<>();
        for (JsonNode row : rows(candles)) {
            LocalDate date = dateOf(row, columns, "begin");
            // Дневную свечу текущей сессии ISS не считаем закрытием.
            if (date == null || date.isBefore(from) || date.isAfter(to)
                    || !date.isBefore(LocalDate.now(MarketCalendar.MOSCOW))) continue;
            result.add(new QuoteCandle(
                    date,
                    decimalAt(row, columns, "open"),
                    decimalAt(row, columns, "high"),
                    decimalAt(row, columns, "low"),
                    decimalAt(row, columns, "close"),
                    longAt(row, columns, "volume"), info.currency(), SOURCE_NAME, info.identity(), null, null));
        }
        return result;
    }

    private List<QuoteCandle> bondDaily(InstrumentInfo info, LocalDate from, LocalDate to) {
        List<QuoteCandle> result = new ArrayList<>();
        int start = 0;
        final int pageSize = 100;
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        for (int page = 0; page < 20; page++) {
            Optional<JsonNode> response = get(
                    "history/" + listingPath(info) + ".json",
                    Map.of(
                            "from", from.toString(),
                            "till", to.toString(),
                            "sort_column", "TRADEDATE",
                            "sort_order", "asc",
                            "limit", String.valueOf(pageSize),
                            "start", String.valueOf(start),
                            "iss.meta", "off",
                            "iss.only", "history,history.cursor"));
            if (response.isEmpty()) break;
            JsonNode history = response.get().get("history");
            if (history == null) break;
            Map<String, Integer> cols = columns(history);
            List<JsonNode> dataRows = rows(history);
            for (JsonNode row : dataRows) {
                if (!info.ticker().equals(textAt(row, cols, "SECID"))
                        || !info.identity().tradingClass().equals(textAt(row, cols, "BOARDID"))) continue;
                LocalDate date = dateOf(row, cols, "TRADEDATE");
                if (date == null || date.isBefore(from) || date.isAfter(to) || !date.isBefore(today)) continue;
                BigDecimal cleanPercent = decimalAt(row, cols, "CLOSE");
                BigDecimal nominal = decimalAt(row, cols, "FACEVALUE");
                BigDecimal accrued = decimalAt(row, cols, "ACCINT");
                String currency = normalizeCurrency(textAt(row, cols, "CURRENCYID"));
                String faceUnit = normalizeCurrency(textAt(row, cols, "FACEUNIT"));
                if (cleanPercent == null || nominal == null || accrued == null
                        || !info.currency().equals(currency)
                        || (!faceUnit.isEmpty() && !info.currency().equals(faceUnit))) continue;
                var bond = new BondPrice(cleanPercent, nominal, accrued, date);
                Instant observedAt = date.atTime(19, 0).atZone(MOEX_ZONE).toInstant();
                if (!bond.isValid() || observedAt.isAfter(Instant.now())) continue;
                BigDecimal volDec = decimalAt(row, cols, "VOLUME");
                Long volume = volDec == null ? null : volDec.longValue();
                result.add(new QuoteCandle(date, null, null, null, null, volume, currency,
                        SOURCE_NAME, info.identity(), bond, observedAt));
            }
            Integer total = cursorTotal(response.get().get("history.cursor"), start, pageSize);
            start += dataRows.size();
            if (total != null ? (start >= total || dataRows.isEmpty()) : dataRows.size() < pageSize) break;
        }
        return result;
    }

    private Integer cursorTotal(JsonNode cursor, int expectedStart, int pageSize) {
        if (cursor == null || cursor.isNull()) return null;
        var cols = columns(cursor);
        var dataRows = rows(cursor);
        if (dataRows.size() != 1) return null;
        var row = dataRows.getFirst();
        BigDecimal idx = decimalAt(row, cols, "INDEX");
        BigDecimal total = decimalAt(row, cols, "TOTAL");
        BigDecimal ps = decimalAt(row, cols, "PAGESIZE");
        if (idx == null || total == null || ps == null || idx.intValue() != expectedStart || ps.intValue() != pageSize) {
            return null;
        }
        return total.intValue();
    }

    private static String listingPath(InstrumentInfo info) {
        String market = info.identity().isBond() ? "bonds" : "shares";
        return "engines/stock/markets/" + market + "/boards/" + info.identity().tradingClass()
                + "/securities/" + info.identity().externalId();
    }

    private Optional<InstrumentInfo> loadInstrument(String ticker, String requestedBoard) {
        var card = get("securities/" + ticker + ".json", Map.of("iss.only", "description,boards")).orElse(null);
        if (card == null) return Optional.empty();
        var metadata = description(card);
        if (!ticker.equals(metadata.get("SECID"))) return Optional.empty();
        JsonNode boards = card.get("boards");
        if (boards == null) return Optional.empty();
        var boardColumns = columns(boards);
        var matching = rows(boards).stream()
                .filter(row -> ticker.equals(textAt(row, boardColumns, "secid")))
                .filter(row -> requestedBoard == null ? "1".equals(textAt(row, boardColumns, "is_primary"))
                        : requestedBoard.equals(textAt(row, boardColumns, "boardid")))
                .filter(row -> "stock".equals(textAt(row, boardColumns, "engine")))
                .toList();
        if (matching.size() != 1) return Optional.empty();
        String market = textAt(matching.getFirst(), boardColumns, "market");
        if (!"shares".equals(market) && !"bonds".equals(market)) {
            return Optional.empty();
        }
        String board = textAt(matching.getFirst(), boardColumns, "boardid");
        if (!board.matches("[A-Z0-9_]{1,32}")) return Optional.empty();
        boolean isBond = "bonds".equals(market);
        String type = metadata.get("TYPE");
        String kind = isBond ? "bond" : switch (type == null ? "" : type) {
            case "common_share", "preferred_share" -> "share";
            case "etf", "exchange_ppif" -> "etf";
            default -> null;
        };
        var identity = new InstrumentIdentity(ticker, null, null, metadata.get("ISIN"), board, kind);
        if (!identity.isValid() || (isBond && identity.isin() == null)) return Optional.empty();
        return get("engines/stock/markets/" + market + "/boards/" + board + "/securities/" + ticker + ".json",
                Map.of("iss.only", "securities")).map(response -> response.get("securities"))
                .flatMap(block -> {
                    var cells = columns(block);
                    var candidates = rows(block).stream()
                            .filter(row -> ticker.equals(textAt(row, cells, "SECID")))
                            .filter(row -> board.equals(textAt(row, cells, "BOARDID"))).toList();
                    if (candidates.size() != 1) return Optional.empty();
                    var row = candidates.getFirst();
                    String currency = normalizeCurrency(textAt(row, cells, "CURRENCYID"));
                    var lot = decimalAt(row, cells, "LOTSIZE");
                    if (!currency.matches("[A-Z]{3}") || lot == null || lot.signum() <= 0
                            || lot.stripTrailingZeros().scale() > 0 || lot.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                        return Optional.empty();
                    }
                    if (isBond) {
                        String faceUnit = normalizeCurrency(textAt(row, cells, "FACEUNIT"));
                        var faceValue = decimalAt(row, cells, "FACEVALUE");
                        if (faceValue == null || faceValue.signum() <= 0
                                || (!faceUnit.isEmpty() && !currency.equals(faceUnit))) {
                            return Optional.empty();
                        }
                    }
                    return Optional.of(new InstrumentInfo(ticker, metadata.getOrDefault("SHORTNAME", metadata.get("NAME")),
                            identity.isin(), currency, lot.intValueExact(), SOURCE_NAME, identity));
                });
    }

    private static String normalizeCurrency(String raw) {
        if (raw == null) return "";
        return "SUR".equals(raw) ? "RUB" : raw;
    }

    private Optional<JsonNode> get(String path, Map<String, String> queryParams) {
        try {
            RestClient.RequestHeadersSpec<?> request = restClient.get().uri(uriBuilder -> {
                var builder = uriBuilder.path(path);
                queryParams.forEach(builder::queryParam);
                return builder.build();
            });
            String response = request.retrieve().body(String.class);
            return Optional.of(objectMapper.readTree(response));
        } catch (HttpClientErrorException.NotFound exception) {
            return Optional.empty();
        } catch (HttpClientErrorException exception) {
            log.warn("MOEX ISS: {} вернул {}", path, exception.getStatusCode().value());
            return Optional.empty();
        }
    }

    /** Описание инструмента приходит блоком description: rows вида [name, title, value, ...]. */
    private Map<String, String> description(JsonNode response) {
        Map<String, String> result = new HashMap<>();
        JsonNode description = response.get("description");
        if (description == null) {
            return result;
        }
        Map<String, Integer> columns = columns(description);
        Integer nameIndex = columns.get("name");
        Integer valueIndex = columns.get("value");
        if (nameIndex == null || valueIndex == null) {
            return result;
        }
        for (JsonNode row : rows(description)) {
            if (row.size() > Math.max(nameIndex, valueIndex)) {
                result.put(row.get(nameIndex).asText(), row.get(valueIndex).asText());
            }
        }
        return result;
    }

    private Map<String, Integer> columns(JsonNode block) {
        Map<String, Integer> result = new HashMap<>();
        JsonNode columnNode = block.get("columns");
        if (columnNode == null) {
            return result;
        }
        for (int index = 0; index < columnNode.size(); index++) {
            result.put(columnNode.get(index).asText(), index);
        }
        return result;
    }

    private List<JsonNode> rows(JsonNode block) {
        JsonNode data = block.get("data");
        if (data == null || !data.isArray()) {
            return List.of();
        }
        List<JsonNode> result = new ArrayList<>();
        data.forEach(result::add);
        return result;
    }

    private BigDecimal decimalAt(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        if (index == null || index >= row.size()) {
            return null;
        }
        JsonNode cell = row.get(index);
        if (cell == null || cell.isNull() || !cell.isNumber()) {
            return null;
        }
        return cell.decimalValue();
    }

    private long longAt(JsonNode row, Map<String, Integer> columns, String column) {
        BigDecimal value = decimalAt(row, columns, column);
        return value == null ? 0L : value.longValue();
    }

    private Optional<Instant> tradeInstant(JsonNode row, Map<String, Integer> columns) {
        try {
            var time = LocalTime.parse(textAt(row, columns, "TRADETIME"));
            String date = textAt(row, columns, "TRADEDATE");
            if (!date.isBlank()) return Optional.of(LocalDate.parse(date).atTime(time).atZone(MOEX_ZONE).toInstant());
            // В ленте сделок SYSTIME — время регистрации именно этой сделки, а не время снимка рынка.
            var recorded = LocalDateTime.parse(textAt(row, columns, "SYSTIME").replace(' ', 'T'));
            var executed = recorded.toLocalDate().atTime(time);
            if (executed.isAfter(recorded)) return Optional.empty();
            return Optional.of(executed.atZone(MOEX_ZONE).toInstant());
        } catch (DateTimeParseException invalidTime) {
            return Optional.empty();
        }
    }

    private String textAt(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        return index == null || index >= row.size() ? "" : row.get(index).asText("");
    }

    private LocalDate dateOf(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        if (index == null || index >= row.size()) {
            return null;
        }
        JsonNode cell = row.get(index);
        if (cell == null || cell.isNull()) {
            return null;
        }
        String text = cell.asText();
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (RuntimeException exception) {
            log.debug("Не удалось разобрать дату '{}'", text);
            return null;
        }
    }
}
