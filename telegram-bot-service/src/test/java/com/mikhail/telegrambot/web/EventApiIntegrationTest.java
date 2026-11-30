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

    @BeforeEach
    void setUp() {
        gateway.clear();
        portfolioClient.portfolios.clear();
        portfolioClient.metrics.clear();
        portfolioClient.calendars.clear();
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
