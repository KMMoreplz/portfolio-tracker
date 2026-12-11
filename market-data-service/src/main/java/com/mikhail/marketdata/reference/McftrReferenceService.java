package com.mikhail.marketdata.reference;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

/** Parses the bounded, descending ISS history page without filling gaps. */
public class McftrReferenceService {
    public record Snapshot(String close, String changePercent, LocalDate date) {}

    private final URI endpoint;
    private final Clock clock;
    private final HttpClient client;
    private Instant nextRequest = Instant.MIN;
    private Snapshot cached;

    McftrReferenceService(URI endpoint, Clock clock, HttpClient client) {
        this.endpoint = endpoint;
        this.clock = clock;
        this.client = client;
    }

    static McftrReferenceService forLoopbackTest(URI endpoint, Clock clock) {
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())) {
            throw new IllegalArgumentException("fixture must be loopback");
        }
        return new McftrReferenceService(endpoint, clock, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    public synchronized Snapshot snapshot() {
        Instant now = clock.instant();
        if (now.isBefore(nextRequest)) return cached;
        cached = null;
        nextRequest = now.plusSeconds(60);
        if (client == null) return null;
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Europe/Moscow")));
        LocalDate through = today.minusDays(1);
        URI uri = URI.create(endpoint + "?from=" + through.minusDays(13) + "&till=" + through
                + "&sort_column=TRADEDATE&sort_order=desc&limit=5&start=0"
                + "&iss.meta=off&iss.only=history%2Chistory.cursor&history.columns=SECID%2CBOARDID%2CTRADEDATE%2CCLOSE%2CCURRENCYID%2CTRADE_SESSION_DATE");
        try {
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json").GET().build();
            var response = client.send(request, info -> McftrIssSupport.limitedBody(8192));
            if (response.statusCode() != 200 || !response.uri().equals(uri)
                    || !response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")) return null;
            cached = parse(response.body(), today);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            return null;
        } finally {
            nextRequest = clock.instant().plusSeconds(60);
        }
        return cached;
    }

    public static Snapshot parse(byte[] bytes, LocalDate todayMoscow) {
        if (bytes.length > 8192) throw new IllegalArgumentException("response exceeds limit");
        JsonNode history = McftrIssSupport.MAPPER.readTree(bytes).get("history");
        if (history == null || !history.has("columns") || !history.has("data")) throw new IllegalArgumentException("missing history");
        JsonNode columns = history.get("columns");
        JsonNode rows = history.get("data");
        if (!columns.isArray() || !rows.isArray() || rows.size() == 0 || rows.size() > 5) throw new IllegalArgumentException("invalid row count");
        Map<String, Integer> index = McftrIssSupport.columnIndex(columns,
                "SECID", "BOARDID", "TRADEDATE", "TRADE_SESSION_DATE", "CLOSE", "CURRENCYID");
        LocalDate through = todayMoscow.minusDays(1), from = through.minusDays(13), previousDate = null, latest = null;
        BigDecimal first = null, second = null;
        for (JsonNode row : rows) {
            var parsed = McftrIssSupport.parseRow(row, columns.size(), index, from, through);
            if (previousDate != null && !parsed.date().isBefore(previousDate)) {
                throw new IllegalArgumentException("invalid date");
            }
            if (first == null) { first = parsed.close(); latest = parsed.date(); }
            else if (second == null) second = parsed.close();
            previousDate = parsed.date();
        }
        String change = second == null ? null : first.subtract(second).multiply(BigDecimal.valueOf(100))
                .divide(second, 2, RoundingMode.HALF_EVEN).toPlainString();
        return new Snapshot(first.toPlainString(), change, latest);
    }
}
