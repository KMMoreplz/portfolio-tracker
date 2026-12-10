package com.mikhail.marketdata.reference;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.HashMap;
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
            var response = client.send(request, info -> new LimitedBody());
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

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return result; }
        public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > 8192 - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IllegalArgumentException("response exceeds limit"));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        public void onError(Throwable error) { result.completeExceptionally(error); }
        public void onComplete() { result.complete(bytes.toByteArray()); }
    }

    public static Snapshot parse(byte[] bytes, LocalDate todayMoscow) {
        if (bytes.length > 8192) throw new IllegalArgumentException("response exceeds limit");
        JsonNode history = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build().readTree(bytes).get("history");
        if (history == null || !history.has("columns") || !history.has("data")) throw new IllegalArgumentException("missing history");
        JsonNode columns = history.get("columns");
        JsonNode rows = history.get("data");
        if (!columns.isArray() || !rows.isArray() || rows.size() == 0 || rows.size() > 5) throw new IllegalArgumentException("invalid row count");
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            String name = columns.get(i).asText();
            if (index.put(name, i) != null) throw new IllegalArgumentException("duplicate column");
        }
        for (String required : new String[]{"SECID", "BOARDID", "TRADEDATE", "TRADE_SESSION_DATE", "CLOSE", "CURRENCYID"}) {
            if (!index.containsKey(required)) throw new IllegalArgumentException("missing column");
        }
        LocalDate through = todayMoscow.minusDays(1), from = through.minusDays(13), previousDate = null, latest = null;
        BigDecimal first = null, second = null;
        for (JsonNode row : rows) {
            if (!row.isArray() || row.size() != columns.size()) throw new IllegalArgumentException("invalid row");
            if (!"MCFTR".equals(text(row, index, "SECID")) || !"RTSI".equals(text(row, index, "BOARDID"))
                    || !"RUB".equals(text(row, index, "CURRENCYID"))) throw new IllegalArgumentException("invalid series");
            LocalDate date = LocalDate.parse(text(row, index, "TRADEDATE"));
            if (!date.equals(LocalDate.parse(text(row, index, "TRADE_SESSION_DATE"))) || date.isBefore(from)
                    || date.isAfter(through) || (previousDate != null && !date.isBefore(previousDate))) {
                throw new IllegalArgumentException("invalid date");
            }
            JsonNode closeNode = row.get(index.get("CLOSE"));
            if (closeNode == null || !closeNode.isNumber()) throw new IllegalArgumentException("invalid close");
            BigDecimal close = new BigDecimal(closeNode.asText());
            if (close.signum() <= 0) throw new IllegalArgumentException("invalid close");
            if (first == null) { first = close; latest = date; }
            else if (second == null) second = close;
            previousDate = date;
        }
        String change = second == null ? null : first.subtract(second).multiply(BigDecimal.valueOf(100))
                .divide(second, 2, RoundingMode.HALF_EVEN).toPlainString();
        return new Snapshot(first.toPlainString(), change, latest);
    }

    private static String text(JsonNode row, Map<String, Integer> index, String field) {
        JsonNode value = row.get(index.get(field));
        if (value == null || !value.isTextual()) throw new IllegalArgumentException("invalid field " + field);
        return value.asText();
    }
}
