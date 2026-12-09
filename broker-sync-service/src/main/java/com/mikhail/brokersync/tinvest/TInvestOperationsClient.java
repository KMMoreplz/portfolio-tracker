package com.mikhail.brokersync.tinvest;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reads one fixed broker query; a return value proves only that its cursor chain ended. */
public final class TInvestOperationsClient implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final String JSON_MEDIA = "application/json";
    private final TInvestOperationsConfig config;
    private final HttpClient http;

    public TInvestOperationsClient(TInvestOperationsConfig config) {
        this.config = Objects.requireNonNull(config);
        this.http = HttpClient.newBuilder().connectTimeout(config.requestTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    public CursorRead readAll(Query query, String token) {
        if (!config.loopback()) throw failure(FailureKind.AUTHORITY_REQUIRED);
        return readAuthorized(query, token, () -> {});
    }

    public TInvestOperationsConfig.Environment environment() { return config.environment(); }

    /** The caller supplies its trusted authority check; it must not cache success or be client-controlled. */
    public CursorRead readAuthorized(Query query, String token, Runnable requireCurrentAuthority) {
        Objects.requireNonNull(query);
        Objects.requireNonNull(requireCurrentAuthority);
        checkToken(token);
        long started = System.nanoTime();
        ObjectNode context = requestContext(query);
        var operations = new ArrayList<SourceOperation>();
        var usedCursors = new HashSet<String>();
        String cursor = null;
        while (true) {
            var page = fetchPage(query, context, cursor, token, requireCurrentAuthority, started, false);
            operations.addAll(page.operations());
            if (page.last()) return new CursorRead(List.copyOf(operations));
            cursor = page.nextCursor();
            if (!usedCursors.add(cursor)) throw failure(FailureKind.CURSOR_CYCLE);
        }
    }

    /** One exchange. The caller owns the durable cursor chain and must authorize each invocation. */
    public SourcePage readPage(Query query, String cursor, String token, Runnable requireCurrentAuthority) {
        checkToken(token);
        var started = System.nanoTime();
        return fetchPage(query, requestContext(query), cursor, token, requireCurrentAuthority, started, true);
    }

    private SourcePage fetchPage(Query query, ObjectNode context, String cursor, String token, Runnable authority, long started,
                                 boolean captureEvidence) {
        var body = context.deepCopy();
        if (cursor != null) body.put("cursor", cursor);
        authority.run();
        var raw = exchange(config.operationsEndpoint(), body, token,
                Math.min(config.requestTimeout().toNanos(), remaining(started)), cursor != null);
        if (captureEvidence) authority.run();
        JsonNode response = parse(raw);
        if (!response.isObject() || !response.path("hasNext").isBoolean() || response.has("code") || response.has("error")) {
            throw failure(FailureKind.INVALID_RESPONSE);
        }
        var operations = new ArrayList<SourceOperation>();
        JsonNode items = response.get("items");
        if (items != null) {
            if (!items.isArray()) throw failure(FailureKind.INVALID_RESPONSE);
            var evidence=captureEvidence ? sourceItems(raw) : List.<String>of();
            int index=0;
            for (JsonNode item : items) {
                if (!item.isObject()) throw failure(FailureKind.INVALID_RESPONSE);
                JsonNode account = item.get("brokerAccountId");
                if (account != null && !account.isNull()
                        && (!account.isString() || (!account.asText().isEmpty() && !query.accountId().equals(account.asText())))) {
                    throw failure(FailureKind.INVALID_RESPONSE);
                }
                operations.add(new SourceOperation((ObjectNode) item,captureEvidence ? evidence.get(index++) : null));
            }
        }
        // Only explicit false is terminal; protobuf's omitted default cannot establish completion here.
        String nextCursor = null;
        if (response.path("hasNext").booleanValue()) {
            JsonNode next = response.path("nextCursor");
            if (!next.isString() || next.asText().isBlank()
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(next.asText())) {
                throw failure(FailureKind.INVALID_RESPONSE);
            }
            nextCursor = next.asText();
        }
        if (!captureEvidence && nextCursor==null) authority.run(); // Preserve the aggregate E5.1/E5.2 API's check cadence.
        remaining(started);
        return new SourcePage(raw, operations, nextCursor);
    }

    /** Extract original UTF-8 item slices after validation. Do not let a serializer round or reshape evidence. */
    private static List<String> sourceItems(byte[] raw) {
        try (var parser=JSON.createParser(raw)) {
            parser.nextToken(); // START_OBJECT, verified by the strict tree parser
            while (parser.nextToken()==JsonToken.PROPERTY_NAME) {
                var name=parser.currentName();
                parser.nextToken();
                if (!"items".equals(name)) { parser.skipChildren(); continue; }
                var items=new ArrayList<String>();
                while (parser.nextToken()!=JsonToken.END_ARRAY) {
                    if (parser.currentToken()!=JsonToken.START_OBJECT) throw failure(FailureKind.INVALID_RESPONSE);
                    int start=Math.toIntExact(parser.currentTokenLocation().getByteOffset());
                    parser.skipChildren();
                    int end=Math.toIntExact(parser.currentLocation().getByteOffset());
                    if (start<0 || end<=start || end>raw.length) throw failure(FailureKind.INVALID_RESPONSE);
                    items.add(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw,start,end-start)).toString());
                }
                return items;
            }
            throw failure(FailureKind.INVALID_RESPONSE);
        } catch (JacksonException | java.nio.charset.CharacterCodingException invalid) {
            throw failure(FailureKind.INVALID_RESPONSE);
        }
    }

    /** One non-mutating RPC probe; no account data escapes and nothing is imported. */
    public void probeOperations(String accountId, String token, Runnable requireCurrentAuthority) {
        checkToken(token);
        long started = System.nanoTime();
        var now = Instant.now();
        var body = JSON.createObjectNode().put("accountId", accountId).put("limit", 3)
                .put("from", now.minusSeconds(1).toString()).put("to", now.toString());
        requireCurrentAuthority.run();
        var response = post(config.operationsEndpoint(), body, token, Math.min(config.requestTimeout().toNanos(), remaining(started)));
        if (response == null || !response.isObject() || response.has("code") || response.has("error")
                || (response.has("items") && !response.get("items").isArray())) throw failure(FailureKind.INVALID_RESPONSE);
        requireCurrentAuthority.run();
        remaining(started);
    }

    /** Account-card access alone is not permission for an operations RPC or proof of account continuity. */
    public List<String> listReadableAccounts(String token, Runnable requireCurrentAuthority) {
        checkToken(token);
        long started = System.nanoTime();
        requireCurrentAuthority.run();
        var response = post(config.accountsEndpoint(), JSON.createObjectNode().put("status", "ACCOUNT_STATUS_OPEN"),
                token, Math.min(config.requestTimeout().toNanos(), remaining(started)));
        if (response == null || !response.isObject()) throw failure(FailureKind.INVALID_RESPONSE);
        var accounts = response.get("accounts");
        var eligible = new ArrayList<String>();
        if (accounts != null) {
            if (!accounts.isArray()) throw failure(FailureKind.INVALID_RESPONSE);
            var seen = new HashSet<String>();
            for (var account : accounts) {
                if (!account.isObject() || !account.path("id").isString()) throw failure(FailureKind.INVALID_RESPONSE);
                var id = account.path("id").asText();
                if (id.isBlank() || !seen.add(id)) throw failure(FailureKind.INVALID_RESPONSE);
                if (isText(account.get("status"), "ACCOUNT_STATUS_OPEN")
                        && isText(account.get("accessLevel"), "ACCOUNT_ACCESS_LEVEL_READ_ONLY")) eligible.add(id);
            }
        }
        requireCurrentAuthority.run();
        remaining(started);
        return List.copyOf(eligible);
    }

    private static boolean isText(JsonNode value, String expected) {
        return value != null && value.isString() && expected.equals(value.asText());
    }

    private static void checkToken(String token) {
        if (token == null || token.isBlank() || token.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException("Expected a non-empty bearer token");
        }
    }

    private JsonNode post(URI endpoint, ObjectNode body, String token, long timeout) {
        return parse(exchange(endpoint, body, token, timeout, false));
    }

    private byte[] exchange(URI endpoint, ObjectNode body, String token, long timeout, boolean continuation) {
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(timeout))
                .header("Content-Type", JSON_MEDIA).header("Accept", JSON_MEDIA)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
        var pending = http.sendAsync(request, info -> info.statusCode() == 200
                ? HttpResponse.BodySubscribers.limiting(HttpResponse.BodySubscribers.ofByteArray(), 16 * 1024 * 1024)
                : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            // Wait for body EOF, not only headers; cancel a stalled exchange including a partial body.
            var response = pending.get(timeout, TimeUnit.NANOSECONDS);
            // The synthetic provider has a dedicated marker. The real REST contract does not establish one.
            if (config.loopback() && continuation && response.statusCode() == 400
                    && response.headers().firstValue("X-Fixture-Error").filter("cursor-rejected"::equals).isPresent()) {
                throw failure(FailureKind.CURSOR_REJECTED);
            }
            if (response.statusCode() != 200) throw new ReadFailure(FailureKind.HTTP_STATUS, response.statusCode());
            return response.body();
        } catch (TimeoutException timeoutReached) {
            pending.cancel(true);
            throw failure(FailureKind.TIMEOUT);
        } catch (ExecutionException unavailable) {
            throw failure(unavailable.getCause() instanceof HttpTimeoutException ? FailureKind.TIMEOUT : FailureKind.TRANSPORT);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw failure(FailureKind.INTERRUPTED);
        }
    }

    private static JsonNode parse(byte[] raw) {
        try {
            var value = JSON.readTree(raw);
            if (value == null || value.isMissingNode()) throw failure(FailureKind.INVALID_RESPONSE);
            return value;
        } catch (JacksonException invalid) {
            throw failure(FailureKind.INVALID_RESPONSE);
        }
    }

    private long remaining(long started) {
        // A caller-supplied time budget, not a row/page or history-coverage limit.
        long time = config.readBudget().toNanos() - (System.nanoTime() - started);
        if (time <= 0) throw failure(FailureKind.TIMEOUT);
        return time;
    }

    private static ObjectNode requestContext(Query query) {
        var body = JSON.createObjectNode().put("accountId", query.accountId());
        if (query.from() != null) body.put("from", query.from().toString());
        if (query.to() != null) body.put("to", query.to().toString());
        if (query.limit() != null) body.put("limit", query.limit());
        var filters = query.filters();
        if (filters != null) {
            if (filters.instrumentId() != null) body.put("instrumentId", filters.instrumentId());
            if (!filters.operationTypes().isEmpty()) {
                var types = body.putArray("operationTypes");
                filters.operationTypes().forEach(types::add);
            }
            if (filters.state() != null) body.put("state", filters.state());
            if (filters.withoutCommissions() != null) body.put("withoutCommissions", filters.withoutCommissions());
            if (filters.withoutTrades() != null) body.put("withoutTrades", filters.withoutTrades());
            if (filters.withoutOvernights() != null) body.put("withoutOvernights", filters.withoutOvernights());
        }
        return body;
    }

    @Override public void close() { http.shutdownNow(); }

    public record Query(String accountId, Instant from, Instant to, Integer limit, Filters filters) {
        public Query {
            if (accountId == null || accountId.isBlank()) throw new IllegalArgumentException("Account is required");
            if (from != null && to != null && from.isAfter(to)) throw new IllegalArgumentException("Reversed period");
            if (limit != null && (limit < 3 || limit > 1000)) {
                throw new IllegalArgumentException("Expected page limit between 3 and 1000, or absent");
            }
        }
        @Override public String toString() { return "TInvestOperationsQuery"; }
    }

    public record Filters(String instrumentId, List<String> operationTypes, String state,
                          Boolean withoutCommissions, Boolean withoutTrades, Boolean withoutOvernights) {
        public Filters {
            operationTypes = operationTypes == null ? List.of() : List.copyOf(operationTypes);
        }
        @Override public String toString() { return "TInvestOperationsFilters"; }
    }

    public static final class SourcePage {
        private final byte[] raw;
        private final List<SourceOperation> operations;
        private final String nextCursor;
        private SourcePage(byte[] raw, List<SourceOperation> operations, String nextCursor) {
            this.raw = raw;
            this.operations = List.copyOf(operations);
            this.nextCursor = nextCursor;
        }
        public byte[] raw() { return raw.clone(); }
        public List<SourceOperation> operations() { return operations; }
        public String nextCursor() { return nextCursor; }
        public boolean last() { return nextCursor == null; }
    }

    public static final class CursorRead {
        private final List<SourceOperation> operations;
        private CursorRead(List<SourceOperation> operations) { this.operations = operations; }
        public List<SourceOperation> operations() { return operations; }
    }

    /** Source JSON values, not normalized movements. Never use as a diagnostic representation. */
    public static final class SourceOperation {
        private final ObjectNode source;
        private final String evidence;
        private SourceOperation(ObjectNode source, String evidence) { this.source = source; this.evidence = evidence; }
        public String evidence() { return evidence; }
        public ObjectNode source() { return source.deepCopy(); }
    }

    public enum FailureKind { HTTP_STATUS, TRANSPORT, TIMEOUT, INTERRUPTED, INVALID_RESPONSE, CURSOR_REJECTED, CURSOR_CYCLE, AUTHORITY_REQUIRED }

    public static final class ReadFailure extends RuntimeException {
        private final FailureKind kind;
        private final Integer httpStatus;

        private ReadFailure(FailureKind kind, Integer httpStatus) {
            super("T-Invest operations read failed: " + kind + (httpStatus == null ? "" : " (HTTP " + httpStatus + ")"));
            this.kind = kind;
            this.httpStatus = httpStatus;
        }
        public FailureKind kind() { return kind; }
        public Integer httpStatus() { return httpStatus; }
    }

    private static ReadFailure failure(FailureKind kind) { return new ReadFailure(kind, null); }
}
