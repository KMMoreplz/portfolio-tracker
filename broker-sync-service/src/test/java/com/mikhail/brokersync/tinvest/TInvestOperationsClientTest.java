package com.mikhail.brokersync.tinvest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class TInvestOperationsClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = "synthetic-only-e51-fixture";
    private static final String PROD = "/rest/tinkoff.public.invest.api.contract.v1.OperationsService/GetOperationsByCursor";
    private static final String SANDBOX = "/rest/tinkoff.public.invest.api.contract.v1.SandboxService/GetSandboxOperationsByCursor";
    private static final String NEXT = "{\"hasNext\":true,\"nextCursor\":\"A\",\"items\":[{\"id\":\"fixture-op\"}]}";
    private static final String END = "{\"hasNext\":false,\"items\":[]}";
    private static final String FROM = "2026-02-01T00:00:00.123456789Z";
    private static final String TO = "2026-02-02T00:00:00Z";
    private static final String QUERY = """
            {"accountId":"fixture-account","from":"2026-02-01T00:00:00.123456789Z","to":"2026-02-02T00:00:00Z",
             "instrumentId":"fixture-instrument","limit":3,"state":"OPERATION_STATE_EXECUTED",
             "operationTypes":["OPERATION_TYPE_SELL","OPERATION_TYPE_BUY"],
             "withoutCommissions":false,"withoutTrades":false,"withoutOvernights":true}
            """;

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final List<Reply> script = new CopyOnWriteArrayList<>();
    private final AtomicInteger hits = new AtomicInteger();
    private volatile Function<Seen, Reply> routedReplies;
    private HttpServer server;
    private ExecutorService workers;
    private URI base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/rest/");
        workers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(workers);
        server.createContext("/", this::respond);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        workers.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRODUCTION", "SANDBOX"})
    void readsAllPagesOnTheSameRouteWithOnlyTheOpaqueCursorChanging(String environment) {
        script.addAll(List.of(ok(NEXT), ok("{\"hasNext\":true,\"nextCursor\":\" B/+?= \",\"items\":[]}"), ok(END)));
        var result = read(environment, true, Duration.ofSeconds(2));
        assertEquals(1, result.operations().size());
        assertEquals("fixture-op", result.operations().getFirst().source().get("id").asText());
        assertTrace(environment.equals("PRODUCTION") ? PROD : SANDBOX, true, null, "A", " B/+?= ");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void currencyConfirmationDoesNotDependOnPositionOrder(boolean aggregates) {
        var payload = new java.util.concurrent.atomic.AtomicReference<>(bondPortfolio("fixture-account", 20, true, false, aggregates));
        routedReplies = req -> {
            if (req.path().endsWith("/GetPortfolio")) return ok(payload.get());
            return enrichmentReply(req, "RUB");
        };
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)))) {
            assertConfirmedBondSnapshot(client.readPortfolio("fixture-account", TOKEN, () -> {}), 20);
            payload.set(bondPortfolio("fixture-account", 19, false, false, aggregates));
            assertConfirmedBondSnapshot(client.readPortfolio("fixture-account", TOKEN, () -> {}), 19);
            payload.set(bondPortfolio("fixture-account", 20, false, false, aggregates));
            int before = seen.size();
            var snapshot = client.readPortfolio("fixture-account", TOKEN, () -> {});
            assertConfirmedBondSnapshot(snapshot, 20);
            var requests = seen.subList(before, seen.size());
            assertEquals(1, requests.stream().filter(req -> req.path().endsWith("/CurrencyBy")).count());
            assertTrue(requests.stream().filter(req -> req.path().endsWith("/GetInstrumentBy")).count() <= 20);
        }
    }

    @Test
    void currencyConfirmationSurvivesConcurrentDisplayLookups() throws Exception {
        var entered = new CountDownLatch(20);
        var release = new CountDownLatch(1);
        routedReplies = req -> {
            if (req.path().endsWith("/GetPortfolio")) {
                String account = req.body().path("accountId").asText();
                return ok(bondPortfolio(account, "display-account".equals(account) ? 20 : 1, false, true, false));
            }
            if (req.path().endsWith("/GetInstrumentBy") && req.body().path("id").asText().startsWith("DISPLAY")) {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
            return enrichmentReply(req, "RUB");
        };
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)));
             var secondClient = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)));
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            assertConfirmedBondSnapshot(secondClient.readPortfolio("fixture-account", TOKEN, () -> {}), 1);
            var displaying = callers.submit(() -> client.readPortfolio("display-account", TOKEN, () -> {}));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS), "fixture must occupy all display slots");
                assertConfirmedBondSnapshot(secondClient.readPortfolio("fixture-account", TOKEN, () -> {}), 1);
                assertFalse(displaying.isDone(), "currency must resolve while the display responses are held");
            } finally {
                release.countDown();
            }
            assertEquals(20, displaying.get(3, TimeUnit.SECONDS).positions().size());
            assertConfirmedBondSnapshot(secondClient.readPortfolio("fixture-account", TOKEN, () -> {}), 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"USD", "", "mismatch", "rejected"})
    void unconfirmedOrForeignCurrencyIsNotValidatedByRubTickerOrCash(String identity) {
        routedReplies = req -> req.path().endsWith("/GetPortfolio")
                ? ok(bondPortfolio("fixture-account", 1, false, true, false)) : enrichmentReply(req, identity);
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)))) {
            var snapshot = client.readPortfolio("fixture-account", TOKEN, () -> {});
            assertTrue(snapshot.hasAllocationGap());
            assertEquals("20000", snapshot.positions().getFirst().valueRub());
            assertEquals("10000", snapshot.cashRub());
        }
    }

    private static void assertConfirmedBondSnapshot(com.mikhail.common.broker.BrokerPortfolio snapshot, int bonds) {
        var positions = snapshot.positions().stream().filter(p -> "bond".equals(p.instrumentType())).toList();
        assertEquals(bonds, positions.size());
        assertTrue(positions.stream().allMatch(p -> "20000".equals(p.valueRub())));
        assertEquals("10000", snapshot.cashRub());
        assertFalse(snapshot.hasAllocationGap(), "confirmed RUB must not be displaced by display lookups");
    }

    private static String bondPortfolio(String account, int count, boolean currencyFirst, boolean withTickers, boolean aggregates) {
        var response = JSON.createObjectNode().put("accountId", account);
        var rows = response.putArray("positions");
        var currency = JSON.createObjectNode().put("figi", "FIXTURE_RUB").put("ticker", "RUB").put("instrumentType", "currency");
        currency.putObject("quantity").put("units", "10000");
        boolean displayOnly = "display-account".equals(account);
        if (currencyFirst) rows.add(currency);
        for (int i = 0; i < count; i++) {
            var row = rows.addObject().put("figi", (displayOnly ? "DISPLAY" : "BOND") + i).put("instrumentType", "bond");
            if (withTickers) row.put("ticker", "E8B" + i);
            row.putObject("quantity").put("units", "20");
            row.putObject("currentPrice").put("currency", "rub").put("units", "998");
            row.putObject("currentNkd").put("currency", "rub").put("units", "2");
        }
        if (!currencyFirst && !displayOnly) rows.add(currency);
        if (aggregates) {
            response.putObject("totalAmountShares").put("currency", "rub").put("units", "0");
            response.putObject("totalAmountBonds").put("currency", "rub").put("units", Integer.toString(count * 20_000));
            response.putObject("totalAmountEtf").put("currency", "rub").put("units", "0");
        }
        return response.toString();
    }

    private static Reply enrichmentReply(Seen req, String identity) {
        if (req.path().endsWith("/GetPositions")) return ok("{\"money\":[{\"currency\":\"rub\",\"units\":\"10000\"}]}");
        boolean currency = req.path().endsWith("/CurrencyBy");
        if (currency && "rejected".equals(identity)) return new Reply(403, "{}", null, Mode.NORMAL);
        String id = req.body().path("id").asText();
        var result = JSON.createObjectNode();
        var instrument = result.putObject("instrument").put("figi", currency && "mismatch".equals(identity) ? "WRONG" : id);
        if (currency) {
            instrument.put("ticker", "RUB");
            if (!identity.isEmpty()) instrument.put("isoCurrencyName", "mismatch".equals(identity) ? "RUB" : identity);
        } else {
            instrument.put("ticker", id).put("name", "Выпуск " + id);
        }
        return ok(result.toString());
    }

    @Test
    void productionPortfolioResolvesTickerByExactFigiWithoutTouchingHistory() {
        script.add(ok("""
                {"accountId":"fixture-account","positions":[{"figi":"FIXTURE001","instrumentType":"share",
                "quantity":{"units":"20","nano":1}}]}
                """));
        script.add(ok("{\"instrument\":{\"figi\":\"FIXTURE001\",\"ticker\":\"E8SBER\",\"name\":\"Сбер — выпуск E8\"}}"));
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)))) {
            var portfolio = client.readPortfolio("fixture-account", TOKEN, () -> {});
            assertEquals("E8SBER", portfolio.positions().getFirst().ticker());
            assertEquals("Сбер — выпуск E8", portfolio.positions().getFirst().instrumentName());
            assertEquals("20.000000001", portfolio.positions().getFirst().quantity());
            assertEquals(3, seen.size());
            assertTrue(seen.getFirst().path().endsWith(".OperationsService/GetPortfolio"));
            assertEquals(JSON.readTree("{\"accountId\":\"fixture-account\"}"), seen.getFirst().body());
            assertTrue(seen.get(1).path().endsWith(".InstrumentsService/GetInstrumentBy"));
            assertEquals(JSON.readTree("{\"id\":\"FIXTURE001\",\"idType\":\"INSTRUMENT_ID_TYPE_FIGI\"}"), seen.get(1).body());
            assertTrue(seen.stream().allMatch(s -> s.authorized() && s.method().equals("POST")));
        }
    }

    @Test
    void wrongMetadataDoesNotReplaceIdentityOrQuantity() {
        script.add(ok("""
                {"accountId":"fixture-account","positions":[{"instrumentUid":"fixture-uid","quantity":{"nano":-5}}]}
                """));
        script.add(ok("{\"instrument\":{\"uid\":\"another-uid\",\"ticker\":\"NOT-MINE\",\"name\":\"Чужая бумага\"}}"));
        try (var client = new TInvestOperationsClient(endpoint("SANDBOX", base, Duration.ofSeconds(2)))) {
            var position = client.readPortfolio("fixture-account", TOKEN, () -> {}).positions().getFirst();
            assertNull(position.ticker());
            assertNull(position.instrumentName());
            assertEquals("fixture-uid", position.instrumentId());
            assertEquals("-0.000000005", position.quantity());
        }
    }

    @Test
    void bondIsinIsExtractedOnlyFromExactMatchingInstrumentMetadata() {
        String portfolioReply = """
                {"accountId":"fixture-account","positions":[
                  {"figi":"BOND001","ticker":"OFZ1","instrumentType":"bond","instrumentName":"ОФЗ 1",
                   "quantity":{"units":"10"},"currentPrice":{"currency":"rub","units":"1000"},"currentNkd":{"currency":"rub","units":"0"}},
                  {"figi":"BOND002","ticker":"OFZ2","instrumentType":"bond","instrumentName":"ОФЗ 2",
                   "quantity":{"units":"5"},"currentPrice":{"currency":"rub","units":"1000"},"currentNkd":{"currency":"rub","units":"0"}}
                ]}
                """;
        routedReplies = req -> {
            if (req.path().endsWith("/GetPortfolio")) {
                return ok(portfolioReply);
            }
            if (req.path().endsWith("/GetInstrumentBy")) {
                String id = req.body().path("id").asText();
                if ("BOND001".equals(id)) {
                    return ok("{\"instrument\":{\"figi\":\"BOND001\",\"ticker\":\"OFZ1\",\"name\":\"ОФЗ 1\",\"isin\":\"RU000A1038V6\"}}");
                }
                if ("BOND002".equals(id)) {
                    return ok("{\"instrument\":{\"figi\":\"OTHER\",\"ticker\":\"OFZ2\",\"name\":\"ОФЗ 2\",\"isin\":\"RU000A1048A1\"}}");
                }
            }
            if (req.path().endsWith("/GetPositions")) {
                return ok("{\"money\":[{\"currency\":\"rub\",\"units\":\"0\"}]}");
            }
            return ok("{}");
        };
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2)))) {
            var positions = client.readPortfolio("fixture-account", TOKEN, () -> {}).positions();
            assertEquals("RU000A1038V6", positions.get(0).isin());
            assertNull(positions.get(1).isin(), "Mismatched FIGI must never assign an ISIN");
        }
    }

    @Test
    void normalizesOptionalSnapshotFieldsWithoutDroppingOtherPositionsOrInventingAmounts() {
        script.add(ok("""
                {"accountId":"fixture-account","totalAmountShares":{"currency":"rub","units":"100"},
                 "totalAmountBonds":{"currency":"rub","units":"1300","nano":9},
                 "totalAmountEtf":{"currency":"rub","units":"30"},
                 "totalAmountPortfolio":{"currency":"rub","units":"1500"},
                 "positions":[
                  {"ticker":"STOCK","figi":"FIXTURE001","instrumentType":"share","quantity":{"units":"2"},
                   "currentPrice":{"currency":"rub","units":"50","nano":1}},
                  {"ticker":"BOND","figi":"FIXTURE002","instrumentType":"bond","quantity":{"units":"1"},
                   "currentPrice":{"currency":"rub","units":"1300"},"currentNkd":{"currency":"rub","nano":9}},
                  {"ticker":"FUND","figi":"FIXTURE003","instrumentType":"etf","quantity":{"units":"3"},
                   "currentPrice":{"currency":"rub","units":"10"}},
                  {"ticker":"FUTURE","figi":"FIXTURE004","instrumentType":"futures","quantity":{"units":"1"}},
                  {"ticker":"UNKNOWN","figi":"FIXTURE005","instrumentType":null,"quantity":null}]}
                """));
        try (var client = new TInvestOperationsClient(endpoint("SANDBOX", base, Duration.ofSeconds(2)))) {
            var result = JSON.valueToTree(client.readPortfolio("fixture-account", TOKEN, () -> {}));
            assertEquals(5, result.path("positions").size());
            assertEquals("50.000000001", result.at("/positions/0/unitPriceRub").asText());
            assertEquals("100.000000002", result.at("/positions/0/valueRub").asText());
            assertEquals("1300", result.at("/positions/1/unitPriceRub").asText());
            assertEquals("0.000000009", result.at("/positions/1/accruedInterestRub").asText());
            assertEquals("1300.000000009", result.at("/positions/1/valueRub").asText());
            assertEquals("30", result.at("/positions/2/valueRub").asText());
            assertTrue(result.at("/positions/4/quantity").isNull());
            assertEquals("1300.000000009", result.path("bondsRub").asText());
            assertTrue(result.path("totalRub").isNull(), "Mixed/unsupported holdings must not look complete");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRODUCTION", "SANDBOX"})
    void cashComesFromTheExactAccountRequestNotFromPortfolioCurrencyValuation(String environment) {
        script.add(ok("""
                {"accountId":"fixture-account"}
                """));
        // PositionsResponse in the source proto does not echo the account ID.
        script.add(ok("""
                {"money":[{"currency":"rub","units":"42","nano":1},{"currency":"usd","units":"90"}],
                 "blocked":[{"currency":"rub","units":"7"}]}
                """));
        try (var client = new TInvestOperationsClient(endpoint(environment, base, Duration.ofSeconds(2)))) {
            var result = JSON.valueToTree(client.readPortfolio("fixture-account", TOKEN, () -> {}));
            assertEquals("42.000000001", result.path("cashRub").asText());
            assertFalse(Instant.parse(result.path("cashReceivedAt").asText())
                    .isBefore(Instant.parse(result.path("receivedAt").asText())));
            assertEquals(JSON.readTree("{\"accountId\":\"fixture-account\"}"), seen.getLast().body());
            assertTrue(seen.getLast().path().endsWith(environment.equals("PRODUCTION")
                    ? ".OperationsService/GetPositions" : ".SandboxService/GetSandboxPositions"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUB", "USD", "", "wrong-id"})
    void onlyVerifiedRubCurrencyRowCanCoexistWithFullTotal(String iso) {
        script.add(ok("""
                {"accountId":"fixture-account","totalAmountCurrencies":{"currency":"rub","units":"42"},
                 "totalAmountPortfolio":{"currency":"rub","units":"182"},"positions":[
                  {"name":"Share","ticker":"STOCK","figi":"FIXTURE001","instrumentType":"share","quantity":{"units":"2"},
                   "currentPrice":{"currency":"rub","units":"40"}},
                  {"name":"Bond", "ticker":"BOND","figi":"FIXTURE002","instrumentType":"bond","quantity":{"units":"1"},
                   "currentPrice":{"currency":"rub","units":"30"},"currentNkd":{"currency":"rub","units":"0"}},
                  {"name":"Fund", "ticker":"FUND","figi":"FIXTURE003","instrumentType":"etf","quantity":{"units":"3"},
                   "currentPrice":{"currency":"rub","units":"10"}},
                  {"ticker":"CASH","figi":"FIXTURE-CURRENCY","instrumentType":"currency","quantity":{"units":"42"},
                   "currentPrice":{"currency":"rub","units":"1"}}]}
                """));
        script.add(ok("""
                {"instrument":{"figi":"%s","ticker":"CASH","currency":"rub","isoCurrencyName":"%s"}}
                """.formatted("wrong-id".equals(iso) ? "FOREIGN" : "FIXTURE-CURRENCY", "wrong-id".equals(iso) ? "RUB" : iso)));
        script.add(ok("""
                {"instrument":{"figi":"FIXTURE002","ticker":"BOND","name":"Bond","isin":"RU000A1038V6"}}
                """));
        script.add(ok("""
                {"money":[{"currency":"rub","units":"42"}]}
                """));
        try (var client = new TInvestOperationsClient(endpoint("SANDBOX", base, Duration.ofSeconds(2)))) {
            var result = client.readPortfolio("fixture-account", TOKEN, () -> {});
            assertEquals("42", result.cashRub());
            assertEquals("RUB".equals(iso) ? "182" : null, result.totalRub());
            assertEquals(!"RUB".equals(iso), result.partial());
            assertEquals(4, result.positions().size());
            assertNull(result.positions().getLast().valueRub(), "Currency row is not a second cash balance");
            assertTrue(seen.get(1).path().endsWith(".InstrumentsService/CurrencyBy"));
        }
    }

    @Test
    void oneConfirmedPageDoesNotRequestItsContinuation() throws Exception {
        script.addAll(List.of(ok(NEXT), ok("{\"hasNext\":false}")));
        try (var client = new TInvestOperationsClient(endpoint("PRODUCTION", base, Duration.ofSeconds(2), Duration.ofSeconds(5)))) {
            var query = query("fixture-account", false);
            client.readPage(query, null, TOKEN, () -> {});
            assertTrace(PROD, false, (String) null);
        }
    }

    @Test
    void preservesSourceValuesPresenceAndAdditiveFieldsWithoutAccountingInterpretation() {
        script.add(ok("""
                {"hasNext":false,"items":[
                  {"id":"fixture-op","brokerAccountId":"fixture-account","state":"OPERATION_STATE_CANCELED",
                   "date":"2026-02-01T01:02:03.123456789Z","payment":{"currency":"rub","units":"-9007199254740993","nano":-345678901},
                   "quantityDone":"0","price":{"currency":"","units":"0","nano":0},"clientInfo":"fixture-metadata",
                   "tradesInfo":{"trades":[{"num":"fixture-trade","date":"2026-02-01T01:02:04.000000001Z"}]},
                   "childOperations":[{"instrumentUid":"fixture-child","payment":{"currency":"usd","units":"0","nano":-9}}]},
                  {"id":"fixture-positive","payment":{"currency":"usd","units":"1","nano":7},"commission":null}]}
                """));
        var result = read("PRODUCTION", false, Duration.ofSeconds(2));
        assertTrace(PROD, false, (String) null);
        var items = result.operations();
        assertEquals(2, items.size());
        JsonNode negative = items.get(0).source();
        assertEquals("OPERATION_STATE_CANCELED", negative.get("state").asText());
        assertEquals("-9007199254740993", negative.at("/payment/units").asText());
        assertTrue(negative.at("/payment/units").isString());
        assertEquals(-345678901, negative.at("/payment/nano").intValue());
        assertEquals("rub", negative.at("/payment/currency").asText());
        assertEquals("2026-02-01T01:02:03.123456789Z", negative.get("date").asText());
        assertEquals("2026-02-01T01:02:04.000000001Z", negative.at("/tradesInfo/trades/0/date").asText());
        assertEquals(-9, negative.at("/childOperations/0/payment/nano").intValue());
        assertEquals("0", negative.get("quantityDone").asText());
        assertFalse(negative.has("quantity"));
        assertFalse(negative.has("commission"));
        assertFalse(negative.has("cancelDateTime"));
        assertEquals("", negative.at("/price/currency").asText());
        assertEquals("fixture-metadata", negative.get("clientInfo").asText());
        assertEquals("usd", items.get(1).source().at("/payment/currency").asText());
        assertEquals(7, items.get(1).source().at("/payment/nano").intValue());
        assertTrue(items.get(1).source().get("commission").isNull());
        assertFalse(result.toString().contains("fixture-op"));
        assertFalse(items.getFirst().toString().contains("fixture-metadata"));
    }

    @Test
    void explicitFalseAllowsAnEmptyRepeatedFieldOmittedByTheSerializer() {
        script.add(ok("{\"hasNext\":false}"));
        assertTrue(read("PRODUCTION", false, Duration.ofSeconds(2)).operations().isEmpty());
        assertTrace(PROD, false, (String) null);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"items\":[]}", "{\"hasNext\":null,\"items\":[]}", "{\"hasNext\":\"false\",\"items\":[]}",
            "{\"hasNext\":true,\"items\":[]}", "{\"hasNext\":true,\"nextCursor\":\" \",\"items\":[]}",
            "{\"hasNext\":true,\"nextCursor\":3,\"items\":[]}", "{\"hasNext\":false,\"items\":{}}",
            "{\"hasNext\":false,\"items\":[null]}", "{\"hasNext\":true,\"hasNext\":false,\"items\":[]}",
            "{\"hasNext\":false} {}", "{", "{\"hasNext\":false,\"items\":[{\"brokerAccountId\":\"wrong-fixture-account\"}]}"
    })
    void malformedLaterPageCannotReturnTheAcceptedPrefixAsACompleteRead(String badPage) {
        script.addAll(List.of(ok(NEXT), ok(badPage)));
        assertFailure("INVALID_RESPONSE", null, Duration.ofSeconds(2));
        assertTrace(PROD, false, null, "A");
    }

    @Test
    void immediatelyRepeatedCursorFailsWithoutAnExtraRequest() {
        script.addAll(List.of(ok(NEXT), ok(NEXT)));
        assertFailure("CURSOR_CYCLE", null, Duration.ofSeconds(2));
        assertTrace(PROD, false, null, "A");
    }

    @Test
    void longerCursorCycleFailsWithoutAnExtraRequest() {
        script.addAll(List.of(ok(NEXT), ok(NEXT.replace("\"A\"", "\"B\"")), ok(NEXT)));
        assertFailure("CURSOR_CYCLE", null, Duration.ofSeconds(2));
        assertTrace(PROD, false, null, "A", "B");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 503})
    void sourceErrorsAreNotEmptySuccessOrAutomaticallyRetried(int status) {
        script.addAll(List.of(ok(NEXT), new Reply(status, TOKEN + " fixture-private-payload", null, Mode.NORMAL)));
        assertFailure("HTTP_STATUS", status, Duration.ofSeconds(2));
        assertTrace(PROD, false, null, "A");
    }

    @Test
    void responseTruncatedAfterHeadersFails() {
        script.addAll(List.of(ok(NEXT), new Reply(200, END, null, Mode.TRUNCATED)));
        assertFailure("TRANSPORT", null, Duration.ofSeconds(2));
        assertTrace(PROD, false, null, "A");
    }

    @Test
    void responseThatStallsAfterHeadersTimesOut() {
        script.addAll(List.of(ok(NEXT), new Reply(200, END, null, Mode.STALLED)));
        assertFailure("TIMEOUT", null, Duration.ofSeconds(1));
        assertTrace(PROD, false, null, "A");
    }

    @Test
    void callerDeadlineStopsEvenAnEndlessSequenceOfDistinctCursors() {
        script.add(ok(NEXT));
        script.add(new Reply(200, "", null, Mode.GENERATED));
        assertFailure("TIMEOUT", null, Duration.ofSeconds(3), Duration.ofSeconds(1));
        assertTrue(hits.get() >= 2, "Fixture must serve a prefix before the caller deadline");
    }

    @Test
    void redirectDoesNotSendARequestToTheTarget() {
        script.add(new Reply(307, "", base.resolve("redirect-target").toString(), Mode.NORMAL));
        assertFailure("HTTP_STATUS", 307, Duration.ofSeconds(2));
        assertTrace(PROD, false, (String) null);
    }

    @Test
    void loopbackEndpointCannotBeSubstitutedByAnExternalAddress() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> endpoint("SANDBOX", URI.create("https://example.invalid/rest/"), Duration.ofSeconds(1)));
        assertFalse(error.toString().contains("example.invalid"));
        assertTrue(seen.isEmpty());
    }

    @Test
    void absentAccountIsRejectedBeforeTransport() {
        assertThrows(IllegalArgumentException.class, () -> query("", false));
        assertTrue(seen.isEmpty());
    }

    private void assertFailure(String kind, Integer status, Duration timeout) {
        assertFailure(kind, status, timeout, Duration.ofSeconds(6));
    }

    private void assertFailure(String kind, Integer status, Duration timeout, Duration deadline) {
        var ex = assertThrows(TInvestOperationsClient.ReadFailure.class, () -> read("PRODUCTION", false, timeout, deadline));
        assertEquals(kind, ex.kind().name());
        assertEquals(status, ex.httpStatus());
        assertNull(ex.getCause(), "Must not retain diagnostics supplied by the source or HTTP library");
        for (String secret : List.of(TOKEN, "fixture-private-payload", "fixture-account", "wrong-fixture-account")) {
            assertFalse(ex.toString().contains(secret), "Diagnostic contains sensitive fixture data");
        }
    }

    private void assertTrace(String path, boolean filtered, String... cursors) {
        assertEquals(cursors.length, seen.size(), "Unexpected request count");
        for (int i = 0; i < cursors.length; i++) {
            Seen attempt = seen.get(i);
            assertEquals(path, attempt.path());
            assertEquals("POST", attempt.method());
            assertTrue(attempt.authorized(), "Fixture authorization mismatch");
            assertTrue(attempt.json(), "Incorrect request media type");
            var expected = (ObjectNode) JSON.readTree(filtered ? QUERY : """
                    {"accountId":"fixture-account","from":"2026-02-01T00:00:00.123456789Z","to":"2026-02-02T00:00:00Z"}
                    """);
            if (cursors[i] != null) expected.put("cursor", cursors[i]);
            assertTrue(expected.equals(attempt.body()), "HTTP request differs from the fixture contract at page " + (i + 1));
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            int i = hits.getAndIncrement();
            var request = new Seen(exchange.getRequestURI().toString(), exchange.getRequestMethod(),
                    ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization")),
                    "application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type")),
                    JSON.readTree(exchange.getRequestBody()));
            seen.add(request);
            Reply reply;
            if (routedReplies != null) reply = routedReplies.apply(request);
            else if (i < script.size()) reply = script.get(i);
            else if (!script.isEmpty() && script.getLast().mode() == Mode.GENERATED) reply = script.getLast();
            else reply = new Reply(500, "", null, Mode.NORMAL);
            if (reply.mode() == Mode.GENERATED) {
                try { Thread.sleep(Duration.ofMillis(70)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                reply = ok("{\"hasNext\":true,\"nextCursor\":\"generated-" + i + "\",\"items\":[]}");
            }
            if (reply.location() != null) exchange.getResponseHeaders().set("Location", reply.location());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] data = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), reply.mode() == Mode.TRUNCATED ? data.length + 10L : data.length);
            if (reply.mode() == Mode.STALLED) {
                exchange.getResponseBody().write(data, 0, 1);
                exchange.getResponseBody().flush();
                try { Thread.sleep(Duration.ofSeconds(4)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            } else {
                exchange.getResponseBody().write(data);
            }
        }
    }

    private static Reply ok(String body) { return new Reply(200, body, null, Mode.NORMAL); }
    private enum Mode { NORMAL, TRUNCATED, STALLED, GENERATED }
    private record Reply(int status, String body, String location, Mode mode) {}
    private record Seen(String path, String method, boolean authorized, boolean json, JsonNode body) {}

    private TInvestOperationsClient.CursorRead read(String environment, boolean filtered, Duration timeout) {
        return read(environment, filtered, timeout, Duration.ofSeconds(6));
    }

    private TInvestOperationsClient.CursorRead read(String environment, boolean filtered, Duration timeout, Duration deadline) {
        try (var client = new TInvestOperationsClient(endpoint(environment, base, timeout, deadline))) {
            return client.readAll(query("fixture-account", filtered), TOKEN);
        }
    }

    private TInvestOperationsConfig endpoint(String environment, URI uri, Duration timeout) {
        return endpoint(environment, uri, timeout, Duration.ofSeconds(6));
    }

    private TInvestOperationsConfig endpoint(String environment, URI uri, Duration timeout, Duration deadline) {
        return TInvestOperationsConfig.loopback(TInvestOperationsConfig.Environment.valueOf(environment), uri, timeout, deadline);
    }

    private TInvestOperationsClient.Query query(String account, boolean filtered) {
        var filters = filtered ? new TInvestOperationsClient.Filters("fixture-instrument", List.of("OPERATION_TYPE_SELL", "OPERATION_TYPE_BUY"),
                "OPERATION_STATE_EXECUTED", false, false, true) : null;
        return new TInvestOperationsClient.Query(account, Instant.parse(FROM), Instant.parse(TO), filtered ? 3 : null, filters);
    }
}
