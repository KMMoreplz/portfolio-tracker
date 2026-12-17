package com.mikhail.telegrambot.web;

import com.mikhail.telegrambot.binding.BindingService;
import com.mikhail.telegrambot.bot.RecordingTelegramGateway;
import com.mikhail.telegrambot.portfolio.LinkResult;
import com.mikhail.telegrambot.portfolio.PortfolioClient;
import com.mikhail.telegrambot.support.StubPortfolioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сценарий уведомлений через REST: привязка чата, событие портфеля от
 * portfolio-service и алерт на изменение цены от market-data-service.
 * Telegram не используется — сообщения записывает {@link RecordingTelegramGateway};
 * portfolio-service подменён {@link StubPortfolioClient}.
 */
@SpringBootTest(properties = {"e1.telegram.portfolio-events-key=portfolio-fixture",
        "e1.telegram.market-events-key=market-fixture",
        "spring.datasource.url=jdbc:h2:mem:e13_bot_integration;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "telegram.bot-token=", "portfolio-service.base-url=http://127.0.0.1:1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventApiIntegrationTest {

    private static final String PORTFOLIO_KEY = "portfolio-fixture";
    private static final String MARKET_KEY = "market-fixture";

    @TestConfiguration
    static class RecordingGatewayConfiguration {

        @Bean
        @Primary
        RecordingTelegramGateway recordingTelegramGateway() {
            return new RecordingTelegramGateway();
        }

        @Bean
        @Primary
        StubPortfolioClient stubPortfolioClient() {
            return new StubPortfolioClient();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BindingService bindingService;

    @Autowired
    private StubPortfolioClient portfolioClient;

    @Autowired
    private RecordingTelegramGateway gateway;

    @Autowired private com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts;
    @Autowired private org.springframework.jdbc.core.simple.JdbcClient jdbc;
    @Autowired private tools.jackson.databind.ObjectMapper json;
    @Autowired private com.mikhail.telegrambot.notification.PayoutDelivery delivery;

    @Test
    void payoutDispatchRechecksAuthorityAndNeverRepeatsAnExternalAttempt() {
        var link = link();
        bindingService.bind(100L,link);
        var owner=link.userId();
        var expired=new com.mikhail.common.events.PayoutCandidateV1(1,java.util.UUID.randomUUID(),owner,java.util.UUID.randomUUID(),"dividend","live");
        var live=new com.mikhail.common.events.PayoutCandidateV1(1,java.util.UUID.randomUUID(),owner,java.util.UUID.randomUUID(),"coupon","live");
        payouts.accept(expired);
        portfolioClient.tokenExpired=true;
        delivery.tick();
        assertThat(payoutOutcome(expired.effectId())).isEqualTo("suppressed");
        portfolioClient.tokenExpired=false;
        payouts.accept(live);
        portfolioClient.unavailable=true;
        delivery.tick();
        assertThat(payoutOutcome(live.effectId())).isEmpty();
        portfolioClient.unavailable=false;
        delivery.tick();
        delivery.tick();
        assertThat(payoutOutcome(live.effectId())).isEqualTo("accepted");
        assertThat(gateway.messages()).hasSize(1);
    }

    @Test
    void payoutTimeoutLeavesUnconfirmedAndDoesNotResendAutomatically() {
        var link = link();
        bindingService.bind(100L, link);
        var live = new com.mikhail.common.events.PayoutCandidateV1(
                1, java.util.UUID.randomUUID(), link.userId(), java.util.UUID.randomUUID(), "dividend", "live");
        payouts.accept(live);
        gateway.failNextPayout = true;
        delivery.tick();
        assertThat(payoutOutcome(live.effectId())).isEqualTo("unconfirmed");
        assertThat(gateway.messages()).hasSize(1);
        gateway.failNextPayout = false;
        delivery.tick();
        delivery.tick();
        assertThat(payoutOutcome(live.effectId())).isEqualTo("unconfirmed");
        assertThat(gateway.messages()).hasSize(1);
    }

    private String payoutOutcome(java.util.UUID effect) {
        return jdbc.sql("SELECT outcome FROM payout_delivery_result WHERE effect_id=:id").param("id",effect)
                .query(String.class).optional().orElse("");
    }

    @Test
    void payoutRoutesShareDeduplicationAndNeverQueueBootstrapOrReplay() throws Exception {
        var owner=901L;
        var live=new com.mikhail.common.events.PayoutCandidateV1(1,java.util.UUID.randomUUID(),owner,java.util.UUID.randomUUID(),"coupon","live");
        var history=new com.mikhail.common.events.PayoutCandidateV1(1,java.util.UUID.randomUUID(),owner,java.util.UUID.randomUUID(),"dividend","bootstrap");
        var replay=new com.mikhail.common.events.PayoutCandidateV1(1,java.util.UUID.randomUUID(),owner,java.util.UUID.randomUUID(),"dividend","replay");
        for (var candidate:java.util.List.of(history,replay,live,live)) {
            var entry=new org.apache.kafka.clients.consumer.ConsumerRecord<>(com.mikhail.common.events.PayoutCandidateV1.TOPIC,
                    0,0L,candidate.key(),json.writeValueAsString(candidate));
            entry.headers().add("event-id",candidate.eventId().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            assertThat(payouts.kafka(entry)).isEqualTo(com.mikhail.events.KafkaInboxPoller.Disposition.APPLIED);
            mockMvc.perform(post("/api/events/payout").header("X-Service-Key",PORTFOLIO_KEY)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(candidate))).andExpect(status().isAccepted());
        }
        assertThat(jdbc.sql("SELECT effect_id FROM payout_candidates WHERE owner_id=:owner").param("owner",owner)
                .query(java.util.UUID.class).list()).containsExactly(live.effectId());
        assertThat(gateway.messages()).isEmpty();
    }

    @BeforeEach
    void setUp() {
        gateway.clear();
        portfolioClient.portfolios.clear();
        portfolioClient.metrics.clear();
        portfolioClient.calendars.clear();
        portfolioClient.ledgerAccounts.clear();
        portfolioClient.ledgerSummaries.clear();
        portfolioClient.ledgerCalendars.clear();
        portfolioClient.threshold = null;
        portfolioClient.tokenExpired = false;
        portfolioClient.unavailable = false;
        bindingService.unbind(100L);
        bindingService.unbind(200L);
    }

    @Test
    void priceChange_withoutTicker_isRejected() throws Exception {
        mockMvc.perform(post("/api/events/price")
                        .header("X-Service-Key", MARKET_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"event":"PRICE_CHANGED","newPrice":310.5,"changePercent":6.2}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void portfolioWebhookWithoutWorkloadKeyIsDenied() throws Exception {
        bindingService.bind(100L, link());
        mockMvc.perform(post("/api/events").contentType(MediaType.APPLICATION_JSON)
                        .content(eventJson("POSITION_CREATED", 1)))
                .andExpect(status().isUnauthorized());
        assertThat(gateway.messages()).isEmpty();
    }

    @Test
    void marketWebhookRejectsPortfolioWorkloadKeyBeforeParsingBody() throws Exception {
        mockMvc.perform(post("/api/events/price").header("X-Service-Key", PORTFOLIO_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/events/price")
                        .header("X-Service-Key", MARKET_KEY)
                        .header("X-Service-Key", MARKET_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/events/payout")
                        .header("X-Service-Key", PORTFOLIO_KEY)
                        .header("Authorization", "Bearer unused-fixture-value")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        assertThat(gateway.messages()).isEmpty();
    }

    @Test
    void validLegacyPositionAndQuoteEventsNeverSendTelegramMessages() throws Exception {
        bindingService.bind(100L, link());
        portfolioClient.addPortfolioWithTicker(1L, "SBER");
        mockMvc.perform(post("/api/events").header("X-Service-Key", PORTFOLIO_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(eventJson("POSITION_CREATED", 1)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.delivered").value(0));
        mockMvc.perform(post("/api/events/price").header("X-Service-Key", MARKET_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(priceJson("6.2")))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.delivered").value(0));
        assertThat(gateway.messages()).isEmpty();
    }

    @Autowired
    private com.mikhail.telegrambot.binding.PendingLinkStore pendingLinks;

    @Test
    void pendingChallengeProofSurvivesInH2AndCanBeCompletedOrRemoved() {
        long chatId = 444L;
        String proof = "b".repeat(43);
        try {
            pendingLinks.save(chatId, proof, java.time.OffsetDateTime.now().plusMinutes(15));
            assertThat(pendingLinks.find(chatId)).contains(proof);
            assertThat(pendingLinks.dueChats(4)).contains(chatId);
            pendingLinks.markChecked(chatId);
            pendingLinks.delete(chatId, "c".repeat(43));
            assertThat(pendingLinks.find(chatId)).contains(proof);
        } finally {
            pendingLinks.delete(chatId, proof);
        }
        assertThat(pendingLinks.find(chatId)).isEmpty();
    }

    @Test
    void botInfoRequiresPortfolioServiceKeyAndReturnsUsername() throws Exception {
        gateway.botUsername = "PortfolioTestBot";
        try {
            mockMvc.perform(get("/api/events/bot-info")).andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/events/bot-info").header("X-Service-Key", MARKET_KEY))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/events/bot-info").header("X-Service-Key", PORTFOLIO_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.username").value("PortfolioTestBot"));
        } finally {
            gateway.botUsername = null;
        }
    }

    private static LinkResult link() {
        return new LinkResult(7L, "user@example.com", "jwt-token", 2592000,
                new BigDecimal("5"));
    }

    private static String eventJson(String eventType, long portfolioId) {
        return """
                {"eventType":"%s","portfolioId":%d,"ownerId":7,"ticker":"SBER","quantity":10,
                 "averagePrice":310.5,"currency":"RUB"}
                """.formatted(eventType, portfolioId);
    }

    private static String priceJson(String changePercent) {
        return """
                {"event":"PRICE_CHANGED","ticker":"SBER","previousPrice":295.6,
                 "newPrice":310.5,"changePercent":%s,"currency":"RUB","source":"moex-iss"}
                """.formatted(changePercent);
    }
}
