package com.mikhail.brokersync.tinvest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class TInvestReadAuthorityTest {
    private static final String TOKEN = "synthetic-e52-account-http";
    private static final String PREFIX = "/rest/tinkoff.public.invest.api.contract.v1.";
    private static final String MORE = "{\"hasNext\":true,\"nextCursor\":\"A\",\"items\":[{\"id\":\"fixture-op\"}]}";
    private static final String END = "{\"hasNext\":false,\"items\":[]}";
    private HttpServer server;
    private URI base;
    private final AtomicBoolean permitted = new AtomicBoolean(true);
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger checks = new AtomicInteger();
    private final List<Reply> script = new ArrayList<>();
    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/rest/");
        server.createContext("/", exchange -> {
            try (exchange) {
                int i = hits.getAndIncrement();
                seen.add(new Seen(exchange.getRequestURI().toString(), exchange.getRequestMethod(),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                        ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))));
                Reply response = i < script.size() ? script.get(i) : new Reply(503, "", false);
                if (response.revoke()) permitted.set(false);
                var bytes = response.json().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    @ParameterizedTest @EnumSource(TInvestOperationsConfig.Environment.class)
    void discoversOnlyOpenReadOnlyAccountsOnTheSelectedContour(TInvestOperationsConfig.Environment environment) throws Throwable {
        script.add(new Reply(200, """
                {"accounts":[
                  {"id":"a","status":"ACCOUNT_STATUS_OPEN","accessLevel":"ACCOUNT_ACCESS_LEVEL_READ_ONLY","name":"not-exported"},
                  {"id":"b","status":"ACCOUNT_STATUS_OPEN","accessLevel":"ACCOUNT_ACCESS_LEVEL_FULL_ACCESS"},
                  {"id":"c","status":"ACCOUNT_STATUS_CLOSED","accessLevel":"ACCOUNT_ACCESS_LEVEL_READ_ONLY"},
                  {"id":"d","status":"ACCOUNT_STATUS_OPEN"},
                  {"id":"e","accessLevel":"ACCOUNT_ACCESS_LEVEL_READ_ONLY"},
                  {"id":"f","status":"ACCOUNT_STATUS_NEW","accessLevel":"ACCOUNT_ACCESS_LEVEL_READ_ONLY"}]}
                """, false));
        try (var client = client(environment)) {
            assertEquals(List.of("a"), accounts(client));
        }
        var rpc = environment == TInvestOperationsConfig.Environment.PRODUCTION ? "UsersService/GetAccounts" : "SandboxService/GetSandboxAccounts";
        assertEquals(List.of(new Seen(PREFIX + rpc, "POST", "{\"status\":\"ACCOUNT_STATUS_OPEN\"}", true)), seen);
        assertEquals(2, checks.get());
    }

    @Test void conflictingCardsCannotAuthorizeAnAccount() throws Throwable {
        script.add(new Reply(200, """
                {"accounts":[
                  {"id":"a","status":"ACCOUNT_STATUS_OPEN","accessLevel":"ACCOUNT_ACCESS_LEVEL_READ_ONLY"},
                  {"id":"a","status":"ACCOUNT_STATUS_OPEN","accessLevel":"ACCOUNT_ACCESS_LEVEL_NO_ACCESS"}]}
                """, false));
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            assertBrokerFailure("INVALID_RESPONSE", () -> accounts(client));
        }
        assertEquals(1, hits.get());
    }

    @Test void unavailableAccountsIsNotAnEmptySuccess() throws Throwable {
        script.add(new Reply(503, "fixture-private-payload", false));
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            assertBrokerFailure("HTTP_STATUS", () -> accounts(client));
        }
        assertEquals(1, hits.get());
    }

    @Test void revokedBeforeDiscoveryDoesNotReadAndRevokedDuringDiscoveryDoesNotReturnCards() throws Throwable {
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            permitted.set(false);
            assertThrows(Revoked.class, () -> accounts(client));
            assertEquals(0, hits.get());
            permitted.set(true);
            script.add(new Reply(200, "{\"accounts\":[]}", true));
            assertThrows(Revoked.class, () -> accounts(client));
            assertEquals(1, hits.get());
        }
    }

    @Test void changedAuthorizationAfterFirstPageStopsBeforeIssuingNextRequest() throws Throwable {
        script.add(new Reply(200, MORE, true));
        script.add(new Reply(200, END, false));
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            assertThrows(Revoked.class, () -> operations(client));
        }
        assertEquals(1, hits.get());
        assertEquals(2, checks.get());
    }

    @Test void changedAuthorizationOnTerminalDoesNotReturnTheResult() throws Throwable {
        script.add(new Reply(200, MORE, false));
        script.add(new Reply(200, END, true));
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            assertThrows(Revoked.class, () -> operations(client));
        }
        assertEquals(2, hits.get());
        assertEquals(3, checks.get());
    }

    @Test void sameAuthorizedScopeGetsBothPagesAndTerminal() throws Throwable {
        script.add(new Reply(200, MORE, false));
        script.add(new Reply(200, END, false));
        try (var client = client(TInvestOperationsConfig.Environment.PRODUCTION)) {
            assertEquals(1, operations(client).operations().size());
        }
        assertEquals(2, hits.get());
        assertEquals(3, checks.get());
    }

    private TInvestOperationsClient client(TInvestOperationsConfig.Environment environment) {
        return new TInvestOperationsClient(TInvestOperationsConfig.loopback(environment, base, Duration.ofSeconds(2), Duration.ofSeconds(6)));
    }

    private void check() {
        checks.incrementAndGet();
        if (!permitted.get()) throw new Revoked();
    }

    private List<String> accounts(TInvestOperationsClient client) {
        return client.listReadableAccounts(TOKEN, this::check);
    }

    private TInvestOperationsClient.CursorRead operations(TInvestOperationsClient client) {
        var query = new TInvestOperationsClient.Query("a", null, null, null, null);
        return client.readAuthorized(query, TOKEN, this::check);
    }

    private static void assertBrokerFailure(String kind, org.junit.jupiter.api.function.Executable action) {
        var failure = assertThrows(TInvestOperationsClient.ReadFailure.class, action);
        assertEquals(kind, failure.kind().name());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains(TOKEN));
        assertFalse(failure.toString().contains("fixture-private-payload"));
    }

    private static final class Revoked extends RuntimeException {}
    private record Reply(int status, String json, boolean revoke) {}
    private record Seen(String path, String method, String body, boolean authorized) {}
}
