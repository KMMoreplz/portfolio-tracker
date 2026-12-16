package com.mikhail.telegrambot.portfolio;

import com.mikhail.telegrambot.binding.BindingService;
import com.mikhail.telegrambot.binding.PendingLinkStore;
import com.mikhail.telegrambot.bot.BotUpdate;
import com.mikhail.telegrambot.bot.CommandHandler;
import com.mikhail.telegrambot.db.ChatBinding;
import com.mikhail.telegrambot.support.InMemoryBindingStore;
import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import com.mikhail.telegrambot.error.TokenExpiredException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestPortfolioClientTest {
    private static final String WORKLOAD = "synthetic-workload-fixture";
    private static final String GRANT = "a".repeat(64);
    private static final String PROOF = "b".repeat(43);
    private static final String CHALLENGE = "{\"confirmationCode\":\"654321\",\"expiresAt\":\"2026-11-30T09:15:00Z\"}";
    private volatile boolean failFirstProposal;
    private volatile boolean acceptedBeforeFailure;
    private volatile int resumeFailureStatus;
    private volatile boolean failUnlink;
    private volatile String acceptedProof;
    private final List<String> proposedProofs = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private RestPortfolioClient client;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        client = new RestPortfolioClient("http://127.0.0.1:" + server.getAddress().getPort(),
                WORKLOAD, new ObjectMapper());
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsWorkloadOnlyForExchangeThenGrantOnlyOnScopedAccountRoutes() {
        assertThat(client.propose("123456", 321L, PROOF)).get()
                .extracting(PortfolioClient.PendingLink::confirmationCode).isEqualTo("654321");
        assertThat(client.result(321L, PROOF)).isEmpty();
        assertThat(client.result(322L, PROOF)).get().extracting(LinkResult::token).isEqualTo(GRANT);
        assertThat(client.listPortfolios(binding(GRANT))).isEmpty();
        var ledgers = client.listLedgerAccounts(binding(GRANT));
        assertThat(ledgers).hasSize(1);
        var summary = client.ledgerSummary(binding(GRANT), ledgers.getFirst()).orElseThrow();
        assertThat(com.mikhail.telegrambot.notification.MessageFormatter.portfolioSummaryWithLedger(List.of(), List.of(summary)))
                .contains("• SBER — 2.125").contains("• BIG — 12345678901234567890.123456789");
        assertThat(client.ledgerCalendar(binding(GRANT), ledgers.getFirst().accountId())).isPresent();
        client.revoke(binding(GRANT));
        client.cancel(321L, PROOF);

        assertThat(seen).extracting(Seen::path).containsExactly("/api/telegram/link", "/api/telegram/result",
                "/api/telegram/result", "/api/telegram/portfolios",
                "/api/telegram/ledger-accounts",
                "/api/telegram/ledger-accounts/" + ledgers.getFirst().accountId() + "/summary",
                "/api/telegram/ledger-accounts/" + ledgers.getFirst().accountId() + "/calendar",
                "/api/telegram/unlink", "/api/telegram/cancel");
        assertThat(seen).allSatisfy(event -> {
            assertThat(event.workload()).isEqualTo(WORKLOAD);
            assertThat(event.bearer()).isNull();
        });
        assertThat(seen.get(3).grant()).isEqualTo(GRANT);
        assertThat(seen.get(3).chat()).isEqualTo("321");
        assertThat(seen.getFirst().grant()).isNull();
    }

    @Test
    void invalidGrantFormatIsNeverSentAndInternalRedirectIsNotFollowed() {
        assertThatThrownBy(() -> client.listPortfolios(binding("not-a-valid-grant"))).isInstanceOf(TokenExpiredException.class);
        assertThat(seen).isEmpty();
        assertThatThrownBy(() -> client.priceAlertThreshold(binding(GRANT)))
                .isInstanceOf(PortfolioServiceUnavailableException.class);
        assertThat(seen).extracting(Seen::path).containsExactly("/api/telegram/settings");
    }

    @Test
    void retryRecoversTheSameConfirmationAfterTheFirstReplyIsLost() {
        var bindings = newBindings();
        var handler = commandHandler(bindings);
        failFirstProposal = true;
        acceptedBeforeFailure = true;
        assertThat(start(handler, 1)).contains("временно недоступен");
        assertThat(start(handler, 2)).contains("Код подтверждения: 654321");
        assertThat(seen).extracting(Seen::path).containsExactly("/api/telegram/link", "/api/telegram/resume");
        assertThat(bindings.find(321L)).isEmpty();
    }

    @Test
    void retryStartsAgainIfTheFirstProposalNeverReachedAuthority() {
        var handler = commandHandler(newBindings());
        failFirstProposal = true;
        assertThat(start(handler, 1)).contains("временно недоступен");
        assertThat(start(handler, 2)).contains("Код подтверждения: 654321");
        assertThat(seen).extracting(Seen::path).containsExactly(
                "/api/telegram/link", "/api/telegram/resume", "/api/telegram/link");
        assertThat(proposedProofs).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    void refusedResumeIsNotTreatedAsAConfirmedAbsence() {
        var handler = commandHandler(newBindings());
        failFirstProposal = true;
        acceptedBeforeFailure = true;
        assertThat(start(handler, 1)).contains("временно недоступен");
        resumeFailureStatus = 401;
        assertThat(start(handler, 2)).contains("временно недоступен");
        resumeFailureStatus = 404; // generic proxy/router response, not a confirmed absent attempt
        assertThat(start(handler, 3)).contains("временно недоступен");
        resumeFailureStatus = 0;
        assertThat(start(handler, 4)).contains("Код подтверждения: 654321");
        assertThat(proposedProofs).hasSize(1);
    }

    @Test
    void unlinkWithInvalidStoredGrantFailsWithoutCallingAuthority() {
        var bindings = newBindings();
        var handler = commandHandler(bindings);
        bindings.bind(321L, new LinkResult(7L, "test@example.com", "invalid-grant-value", 0, null));
        String reply = unlink(handler);
        assertThat(reply).contains("/start");
        assertThat(bindings.find(321L)).isPresent();
        assertThat(seen).isEmpty();
    }

    @Test
    void failedRemoteUnlinkKeepsTheNewGrantUntilAuthorityAcknowledges() {
        var bindings = newBindings();
        var handler = commandHandler(bindings);
        bindings.bind(321L, new LinkResult(7L, "test@example.com", GRANT, 0, null));
        failUnlink = true;
        assertThat(unlink(handler)).contains("временно недоступен");
        assertThat(bindings.find(321L)).isPresent();
        failUnlink = false;
        assertThat(unlink(handler)).contains("Чат отвязан");
        assertThat(bindings.find(321L)).isEmpty();
        assertThat(seen).extracting(Seen::path).containsExactly("/api/telegram/unlink", "/api/telegram/unlink");
    }

    private static String start(CommandHandler handler, long updateId) {
        return handler.handle(new BotUpdate(updateId, 321L, "/start 123456"));
    }

    private static String unlink(CommandHandler handler) {
        return handler.handle(new BotUpdate(5L, 321L, "/unlink"));
    }

    private static BindingService newBindings() {
        return new BindingService(new InMemoryBindingStore());
    }

    private CommandHandler commandHandler(BindingService bindings) {
        var state = new java.util.HashMap<Long, String>();
        var pending = new PendingLinkStore() {
            public void save(long id, String proof, OffsetDateTime expires) { state.put(id, proof); }
            public java.util.Optional<String> find(long id) { return java.util.Optional.ofNullable(state.get(id)); }
            public void delete(long id, String proof) { state.remove(id, proof); }
            public List<Long> dueChats(int limit) { return List.of(); }
            public void markChecked(long id) {}
        };
        return new CommandHandler(bindings, client, pending);
    }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            var h = exchange.getRequestHeaders();
            seen.add(new Seen(path, h.getFirst("X-Service-Key"), h.getFirst("Authorization"),
                    h.getFirst("X-Telegram-Grant"), h.getFirst("X-Telegram-Chat-Id")));
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            switch (path) {
                case "/api/telegram/link" -> {
                    String proof = new ObjectMapper().readTree(request).path("proof").asText();
                    proposedProofs.add(proof);
                    if (failFirstProposal) {
                        failFirstProposal = false;
                        if (acceptedBeforeFailure) acceptedProof = proof;
                        respond(exchange, 503, null);
                    } else {
                        acceptedProof = proof;
                        respond(exchange, 202, CHALLENGE);
                    }
                }
                case "/api/telegram/resume" -> {
                    String proof = new ObjectMapper().readTree(request).path("proof").asText();
                    if (!WORKLOAD.equals(h.getFirst("X-Service-Key"))) respond(exchange, 401, null);
                    else if (resumeFailureStatus != 0) respond(exchange, resumeFailureStatus, null);
                    else if (proof.equals(acceptedProof)) respond(exchange, 202, CHALLENGE);
                    else respond(exchange, 404, "{\"state\":\"absent\"}");
                }
                case "/api/telegram/result" -> {
                    if (request.contains("322")) respond(exchange, 200,
                            "{\"userId\":7,\"email\":\"test@example.com\",\"token\":\"" + GRANT + "\"}");
                    else respond(exchange, 202, null);
                }
                case "/api/telegram/portfolios" -> respond(exchange, 200, "[]");
                case "/api/telegram/ledger-accounts" -> respond(exchange, 200, """
                        [{"accountId":"11111111-1111-1111-1111-111111111111","mode":"MANUAL","firstFactDay":"2026-02-01","openConflictsCount":0}]
                        """);
                case "/api/telegram/ledger-accounts/11111111-1111-1111-1111-111111111111/summary" -> respond(exchange, 200, """
                        {"status":"confirmed","reasons":[],"currency":"RUB","cash":{"RUB":"1000"},"payoutCredits":{},"positions":[{"instrumentId":1,"ticker":"SBER","quantity":"2.125","costBasis":"100"},{"instrumentId":2,"ticker":"BIG","quantity":"12345678901234567890.123456789","costBasis":null}]}
                        """);
                case "/api/telegram/ledger-accounts/11111111-1111-1111-1111-111111111111/calendar" -> respond(exchange, 200, """
                        {"status":"confirmed","announcementsAvailable":true,"facts":[],"announcements":[]}
                        """);
                case "/api/telegram/unlink" -> respond(exchange, failUnlink ? 503 : 204, null);
                case "/api/telegram/cancel" -> respond(exchange, 204, null);
                case "/api/telegram/settings" -> {
                    exchange.getResponseHeaders().set("Location", "/unexpected");
                    respond(exchange, 302, "not settings");
                }
                default -> respond(exchange, 404, null);
            }
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes == null ? -1 : bytes.length);
        if (bytes != null) exchange.getResponseBody().write(bytes);
    }

    private static ChatBinding binding(String token) {
        return new ChatBinding(321L, 7L, "test@example.com", token, true, OffsetDateTime.now());
    }

    private record Seen(String path, String workload, String bearer, String grant, String chat) {}
}
