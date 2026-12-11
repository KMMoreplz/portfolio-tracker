package com.mikhail.marketdata.reference;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Shared bounded HTTP body reader and strict MOEX ISS MCFTR row parser. */
final class McftrIssSupport {
    static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private McftrIssSupport() {}

    record ParsedRow(LocalDate date, BigDecimal close) {}

    static HttpResponse.BodySubscriber<byte[]> limitedBody(int maxBytes) {
        return new LimitedBody(maxBytes);
    }

    static Map<String, Integer> columnIndex(JsonNode columns, String... requiredColumns) {
        if (columns == null || !columns.isArray()) {
            throw new IllegalArgumentException("missing columns");
        }
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            String name = columns.get(i).asText();
            if (index.put(name, i) != null) {
                throw new IllegalArgumentException("duplicate column");
            }
        }
        for (String required : requiredColumns) {
            if (!index.containsKey(required)) {
                throw new IllegalArgumentException("missing column " + required);
            }
        }
        return index;
    }

    static ParsedRow parseRow(JsonNode row, int columnCount, Map<String, Integer> index, LocalDate from, LocalDate through) {
        if (!row.isArray() || row.size() != columnCount) {
            throw new IllegalArgumentException("invalid row");
        }
        if (!"MCFTR".equals(text(row, index, "SECID"))
                || !"RTSI".equals(text(row, index, "BOARDID"))
                || !"RUB".equals(text(row, index, "CURRENCYID"))) {
            throw new IllegalArgumentException("invalid series");
        }
        LocalDate date = LocalDate.parse(text(row, index, "TRADEDATE"));
        if (!date.equals(LocalDate.parse(text(row, index, "TRADE_SESSION_DATE")))
                || date.isBefore(from) || date.isAfter(through)) {
            throw new IllegalArgumentException("invalid date");
        }
        JsonNode closeNode = row.get(index.get("CLOSE"));
        if (closeNode == null || !closeNode.isNumber()) {
            throw new IllegalArgumentException("invalid close");
        }
        BigDecimal close = new BigDecimal(closeNode.asText());
        if (close.signum() <= 0) {
            throw new IllegalArgumentException("invalid close");
        }
        return new ParsedRow(date, close);
    }

    static String text(JsonNode row, Map<String, Integer> index, String field) {
        JsonNode value = row.get(index.get(field));
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("invalid field " + field);
        }
        return value.asText();
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        private LimitedBody(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override public CompletionStage<byte[]> getBody() { return result; }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > maxBytes - bytes.size()) {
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

        @Override public void onError(Throwable error) { result.completeExceptionally(error); }

        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
