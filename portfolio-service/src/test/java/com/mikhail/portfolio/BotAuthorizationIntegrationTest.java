package com.mikhail.portfolio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {"e1.telegram.workload-key=synthetic-workload-fixture", "notifications.webhook-url="})
@AutoConfigureMockMvc
@Testcontainers
class BotAuthorizationIntegrationTest {

    @Container
    static PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.market-data.base-url", () -> "");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;

    private TestBrowserSession browser;

    @BeforeEach
    void registerUser() throws Exception {
        jdbc.sql("DELETE FROM telegram_rate_limit").update();
        jdbc.sql("DELETE FROM telegram_binding").update();
        jdbc.sql("DELETE FROM telegram_link_intent").update();
        browser = register();
    }

    private static final String WORKLOAD = "synthetic-workload-fixture";
    private static final String PROOF = "a".repeat(43);
    private static final long CHAT = 321L;

    @Test
    void evenValidCodeCannotBeExchangedWithoutBotWorkloadIdentity() throws Exception {
        String code = generateCode();
        mockMvc.perform(post("/api/telegram/link").contentType(MediaType.APPLICATION_JSON)
                        .content(linkJson(code, CHAT, PROOF)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void botOnlyReceivesChallengeBeforeOwnerConfirms() throws Exception {
        String code = generateCode();
        mockMvc.perform(post("/api/telegram/link").header("X-Service-Key", WORKLOAD)
                        .contentType(MediaType.APPLICATION_JSON).content(linkJson(code, CHAT, PROOF)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.confirmationCode").isNotEmpty())
                .andExpect(jsonPath("$.token").doesNotExist());
    }

    @Test
    void pendingLinkRequiresOwnerThenOnlyDedicatedRoutesWorkUntilRevoked() throws Exception {
        String code = generateCode();
        String challenge = challenge(code, CHAT, PROOF);
        result(CHAT, PROOF).andExpect(status().isAccepted()).andExpect(jsonPath("$.token").doesNotExist());
        confirm(register(), challenge).andExpect(status().isBadRequest());
        confirm(browser, challenge).andExpect(status().isNoContent());
        String grant = grant(CHAT, PROOF);
        assertThat(grant(CHAT, PROOF)).isEqualTo(grant);
        result(CHAT + 1, PROOF).andExpect(status().isUnauthorized());
        confirm(browser, challenge).andExpect(status().isBadRequest());

        long mine = createPortfolio(browser, "Owned fixture");
        long other = createPortfolio(register(), "Other fixture");
        var otherBrowser = register();
        String ownedLedger = body(mockMvc.perform(post("/api/ledger-accounts").with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn()).get("accountId").asString();
        String otherLedger = body(mockMvc.perform(post("/api/ledger-accounts").with(otherBrowser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn()).get("accountId").asString();
        botGet("/api/telegram/portfolios", CHAT, grant).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(mine));
        botGet("/api/telegram/ledger-accounts", CHAT, grant).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].accountId").value(ownedLedger));
        botGet("/api/telegram/ledger-accounts/" + ownedLedger + "/summary", CHAT, grant).andExpect(status().isOk());
        botGet("/api/telegram/ledger-accounts/" + ownedLedger + "/calendar", CHAT, grant).andExpect(status().isOk());
        botGet("/api/telegram/ledger-accounts/" + otherLedger + "/summary", CHAT, grant).andExpect(status().isNotFound());
        botGet("/api/telegram/ledger-accounts/" + otherLedger + "/calendar", CHAT, grant).andExpect(status().isNotFound());
        var brokerPortfolio = "/api/telegram/ledger-accounts/" + otherLedger + "/broker-portfolio";
        mockMvc.perform(get(brokerPortfolio).with(browser)).andExpect(status().isUnauthorized());
        botGet(brokerPortfolio, CHAT + 1, grant).andExpect(status().isUnauthorized());
        botGet(brokerPortfolio, CHAT, grant).andExpect(status().isNotFound());
        botGet("/api/telegram/portfolios/" + mine + "/metrics", CHAT, grant).andExpect(status().isOk());
        botGet("/api/telegram/portfolios/" + other + "/metrics", CHAT, grant).andExpect(status().isNotFound());
        botGet("/api/telegram/portfolios/" + other + "/dividend-calendar", CHAT, grant).andExpect(status().isNotFound());
        botGet("/api/telegram/settings", CHAT, grant).andExpect(status().isOk())
                .andExpect(jsonPath("$.telegramLinkCode").doesNotExist());
        botGet("/api/telegram/portfolios", CHAT + 1, grant).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/portfolios").header(HttpHeaders.AUTHORIZATION, "Bearer " + grant))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/portfolios").with(csrf()).header(HttpHeaders.AUTHORIZATION, "Bearer " + grant)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"no\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/telegram/portfolios").header("X-Telegram-Chat-Id", CHAT)
                        .header("X-Telegram-Grant", grant))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/telegram/portfolios").header("X-Service-Key", WORKLOAD)
                        .header("Authorization", "Bearer unused-fixture-value")
                        .header("X-Telegram-Chat-Id", CHAT).header("X-Telegram-Grant", grant))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/telegram/portfolios")
                        .header("X-Service-Key", WORKLOAD).header("X-Service-Key", WORKLOAD)
                        .header("X-Telegram-Chat-Id", CHAT).header("X-Telegram-Grant", grant))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/telegram/unlink").header("X-Service-Key", WORKLOAD)
                        .header("X-Telegram-Chat-Id", CHAT).header("X-Telegram-Grant", grant))
                .andExpect(status().isNoContent());
        botGet("/api/telegram/portfolios", CHAT, grant).andExpect(status().isUnauthorized());
        botGet("/api/telegram/ledger-accounts", CHAT, grant).andExpect(status().isUnauthorized());
        botGet(brokerPortfolio, CHAT, grant).andExpect(status().isUnauthorized());
        result(CHAT, PROOF).andExpect(status().isUnauthorized());
        String nextProof = "b".repeat(43);
        confirm(browser, challenge(generateCode(), CHAT, nextProof)).andExpect(status().isNoContent());
        String nextGrant = grant(CHAT, nextProof);
        assertThat(nextGrant).isNotEqualTo(grant);
        botGet("/api/telegram/portfolios", CHAT, nextGrant).andExpect(status().isOk());
        botGet("/api/telegram/portfolios", CHAT, grant).andExpect(status().isUnauthorized());
    }

    @Test
    void twoDifferentChatsCannotRedeemOneLinkIntentConcurrently() throws Exception {
        String code = generateCode();
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { ready.countDown(); assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return proposal(code, 411, PROOF).andReturn().getResponse().getStatus(); });
            var second = pool.submit(() -> { ready.countDown(); assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return proposal(code, 412, PROOF).andReturn().getResponse().getStatus(); });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); go.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 401);
        }
    }

    @Test
    void repeatedWrongCodeAttemptsAreLimitedPerChat() throws Exception {
        String stale = generateCode();
        jdbc.sql("UPDATE telegram_link_intent SET expires_at = clock_timestamp() - INTERVAL '1 minute'").update();
        for (int i = 0; i < 5; i++) proposal(stale, 782, PROOF).andExpect(status().isUnauthorized());
        proposal(stale, 782, PROOF).andExpect(status().isTooManyRequests());
        proposal(generateCode(), 783, PROOF).andExpect(status().isAccepted());
    }

    @Test
    void malformedCodesAreRejectedAndRegeneratingInvalidatesPreviousCode() throws Exception {
        proposal("oops", CHAT, PROOF).andExpect(status().isBadRequest());
        String previous = generateCode();
        String current = generateCode();
        for (int i = 0; previous.equals(current) && i < 5; i++) current = generateCode();
        assertThat(current).isNotEqualTo(previous);
        proposal(previous, CHAT, PROOF).andExpect(status().isUnauthorized());
        proposal(current, CHAT, PROOF).andExpect(status().isAccepted());
    }

    @Test
    void expiryIsFifteenMinutesAndConfirmationCannotExtendIt() throws Exception {
        var earliest = java.time.OffsetDateTime.now().plusMinutes(15);
        JsonNode response = body(mockMvc.perform(post("/api/settings/telegram/link-code")
                        .with(browser))
                .andExpect(status().isOk()).andReturn());
        var latest = java.time.OffsetDateTime.now().plusMinutes(15);
        String code = response.path("telegramLinkCode").asText();
        var expiry = java.time.OffsetDateTime.parse(response.path("telegramLinkCodeExpiresAt").asText());
        assertThat(expiry.toInstant()).isBetween(earliest.toInstant(), latest.toInstant());
        var storedExpiry = jdbc.sql("SELECT expires_at FROM telegram_link_intent")
                .query(java.time.OffsetDateTime.class).single();
        assertThat(java.time.Duration.between(expiry, storedExpiry).abs())
                .isLessThanOrEqualTo(java.time.Duration.ofNanos(1000));
        String confirmation = challenge(code, CHAT, PROOF);
        jdbc.sql("UPDATE telegram_link_intent SET expires_at = clock_timestamp() - INTERVAL '1 second' WHERE chat_id = :chat")
                .param("chat", CHAT).update();
        confirm(browser, confirmation).andExpect(status().isBadRequest());
        assertThat(jdbc.sql("SELECT count(*) FROM telegram_binding WHERE chat_id = :chat")
                .param("chat", CHAT).query(Long.class).single()).isZero();
    }

    @Test
    void botCanReadOwnAlertThresholdButNotWriteWebSettings() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/settings")
                        .with(browser).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priceAlertThreshold\":2.5}"))
                .andExpect(status().isOk());
        confirm(browser, challenge(generateCode(), CHAT, PROOF)).andExpect(status().isNoContent());
        String grant = grant(CHAT, PROOF);
        botGet("/api/telegram/settings", CHAT, grant).andExpect(status().isOk())
                .andExpect(jsonPath("$.priceAlertThreshold").value(2.5));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/settings")
                        .with(csrf()).header(HttpHeaders.AUTHORIZATION, "Bearer " + grant).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priceAlertThreshold\":10}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void browserSessionAloneCannotCallTelegramWorkload() throws Exception {
        mockMvc.perform(get("/api/telegram/settings").with(browser))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void cancelledIntentCannotBeConfirmedAndCannotYieldGrant() throws Exception {
        String confirmation = challenge(generateCode(), CHAT, PROOF);
        mockMvc.perform(post("/api/telegram/cancel").header("X-Service-Key", WORKLOAD)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chatId\":" + CHAT + ",\"proof\":\"" + PROOF + "\"}"))
                .andExpect(status().isNoContent());
        confirm(browser, confirmation).andExpect(status().isBadRequest());
        result(CHAT, PROOF).andExpect(status().isUnauthorized());
    }

    private org.springframework.test.web.servlet.ResultActions proposal(String code, long chat, String proof)
            throws Exception {
        return mockMvc.perform(post("/api/telegram/link").header("X-Service-Key", WORKLOAD)
                .contentType(MediaType.APPLICATION_JSON).content(linkJson(code, chat, proof)));
    }

    @Test
    void pendingChallengeCanBeRecoveredOnlyByItsWorkloadAndProofWithoutExtendingExpiry() throws Exception {
        String code = generateCode();
        JsonNode issued = body(proposal(code, CHAT, PROOF).andExpect(status().isAccepted()).andReturn());
        result(CHAT, PROOF).andExpect(status().isAccepted()).andExpect(jsonPath("$.confirmationCode").doesNotExist());
        resume("", CHAT, PROOF).andExpect(status().isUnauthorized());
        resume(WORKLOAD, CHAT + 1, PROOF).andExpect(status().isNotFound());
        resume(WORKLOAD, CHAT, "x".repeat(43)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.state").value("absent"));
        resume(WORKLOAD, CHAT, PROOF).andExpect(status().isAccepted())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.confirmationCode").value(issued.path("confirmationCode").asText()))
                .andExpect(jsonPath("$.expiresAt").value(issued.path("expiresAt").asText()))
                .andExpect(jsonPath("$.token").doesNotExist());
        confirm(browser, issued.path("confirmationCode").asText()).andExpect(status().isNoContent());
        resume(WORKLOAD, CHAT, PROOF).andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value(grant(CHAT, PROOF)))
                .andExpect(jsonPath("$.confirmationCode").doesNotExist());
    }

    @Test
    void resumeReportsAuthoritativeAbsenceForExpiredAttempt() throws Exception {
        challenge(generateCode(), CHAT, PROOF);
        jdbc.sql("UPDATE telegram_link_intent SET expires_at = clock_timestamp() - INTERVAL '1 second'").update();
        resume(WORKLOAD, CHAT, PROOF).andExpect(status().isNotFound());
    }

    @Test
    void anotherOwnerCanConfirmAfterAnExpiredBindingWithoutRevivingItsGrant() throws Exception {
        confirm(browser, challenge(generateCode(), CHAT, PROOF)).andExpect(status().isNoContent());
        String originalGrant = grant(CHAT, PROOF);
        jdbc.sql("UPDATE telegram_binding SET expires_at = clock_timestamp() - INTERVAL '1 second' WHERE chat_id = :chat")
                .param("chat", CHAT).update();
        botGet("/api/telegram/portfolios", CHAT, originalGrant).andExpect(status().isUnauthorized());
        var nextOwner = register();
        String nextProof = "z".repeat(43);
        confirm(nextOwner, challenge(issueFor(nextOwner), CHAT, nextProof)).andExpect(status().isNoContent());
        assertThat(grant(CHAT, nextProof)).isNotEqualTo(originalGrant);
        result(CHAT, PROOF).andExpect(status().isUnauthorized());
        botGet("/api/telegram/portfolios", CHAT, originalGrant).andExpect(status().isUnauthorized());
    }

    @Test
    void anotherOwnerCannotReplaceAStillActiveChatBinding() throws Exception {
        confirm(browser, challenge(generateCode(), CHAT, PROOF)).andExpect(status().isNoContent());
        String originalGrant = grant(CHAT, PROOF);
        var nextOwner = register();
        String nextProof = "z".repeat(43);
        confirm(nextOwner, challenge(issueFor(nextOwner), CHAT, nextProof)).andExpect(status().isConflict());
        botGet("/api/telegram/portfolios", CHAT, originalGrant).andExpect(status().isOk());
        result(CHAT, nextProof).andExpect(status().isAccepted());
    }

    @Test
    void concurrentConfirmationsOfAnExpiredChatHaveExactlyOneWinner() throws Exception {
        confirm(browser, challenge(generateCode(), CHAT, PROOF)).andExpect(status().isNoContent());
        jdbc.sql("UPDATE telegram_binding SET expires_at = clock_timestamp() - INTERVAL '1 second'").update();
        var firstOwner = register();
        var secondOwner = register();
        String first = challenge(issueFor(firstOwner), CHAT, "w".repeat(43));
        String second = challenge(issueFor(secondOwner), CHAT, "z".repeat(43));
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { ready.countDown(); assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return confirm(firstOwner, first).andReturn().getResponse().getStatus(); });
            var b = pool.submit(() -> { ready.countDown(); assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return confirm(secondOwner, second).andReturn().getResponse().getStatus(); });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); go.countDown();
            assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(204, 409);
        }
    }

    private org.springframework.test.web.servlet.ResultActions resume(String workload, long chat, String proof)
            throws Exception {
        return mockMvc.perform(post("/api/telegram/resume").header("X-Service-Key", workload)
                .contentType(MediaType.APPLICATION_JSON).content("{\"chatId\":" + chat + ",\"proof\":\"" + proof + "\"}"));
    }

    private String issueFor(TestBrowserSession owner) throws Exception {
        return body(mockMvc.perform(post("/api/settings/telegram/link-code")
                        .with(owner))
                .andExpect(status().isOk()).andReturn()).path("telegramLinkCode").asText();
    }

    private String challenge(String code, long chat, String proof) throws Exception {
        String challenge = body(proposal(code, chat, proof).andExpect(status().isAccepted()).andReturn())
                .get("confirmationCode").asString();
        assertThat(body(proposal(code, chat, proof).andExpect(status().isAccepted()).andReturn())
                .get("confirmationCode").asString()).isEqualTo(challenge);
        return challenge;
    }

    private org.springframework.test.web.servlet.ResultActions confirm(TestBrowserSession bearer, String challenge) throws Exception {
        return mockMvc.perform(post("/api/settings/telegram/confirm").with(bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + challenge + "\"}"));
    }

    private org.springframework.test.web.servlet.ResultActions result(long chat, String proof) throws Exception {
        return mockMvc.perform(post("/api/telegram/result").header("X-Service-Key", WORKLOAD)
                .contentType(MediaType.APPLICATION_JSON).content("{\"chatId\":" + chat + ",\"proof\":\"" + proof + "\"}"));
    }

    private long createPortfolio(TestBrowserSession bearer, String name) throws Exception {
        return body(mockMvc.perform(post("/api/portfolios").with(bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"baseCurrency\":\"RUB\"}"))
                .andExpect(status().isCreated()).andReturn()).get("id").asLong();
    }

    private String grant(long chat, String proof) throws Exception {
        return body(result(chat, proof).andExpect(status().isOk()).andReturn()).get("token").asString();
    }

    private org.springframework.test.web.servlet.ResultActions botGet(String path, long chat, String grant) throws Exception {
        return mockMvc.perform(get(path).header("X-Service-Key", WORKLOAD)
                .header("X-Telegram-Chat-Id", chat).header("X-Telegram-Grant", grant));
    }

    private JsonNode body(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsByteArray());
    }

    private static String linkJson(String code, long chatId, String proof) {
        return """
                {"code":"%s","chatId":%d,"proof":"%s"}
                """.formatted(code, chatId, proof);
    }

    private String generateCode() throws Exception {
        MvcResult generated = mockMvc.perform(post("/api/settings/telegram/link-code")
                        .with(browser))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(generated.getResponse().getContentAsString())
                .get("telegramLinkCode").asString();
    }

    private TestBrowserSession register() throws Exception {
        return TestBrowserSession.registerAndLogin(mockMvc, "bot-" + java.util.UUID.randomUUID() + "@example.invalid");
    }
}
