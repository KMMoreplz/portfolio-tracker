package com.mikhail.portfolio.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TelegramBotProfileClientTest {

    @Test
    void configuredUsernameOverridesRemoteLookup() {
        var builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        var client = new TelegramBotProfileClient(
                new ObjectMapper(),
                "@MyDemoBot",
                "http://telegram-bot-service:8082/api/events",
                "pt-p-event-key",
                builder.build(),
                Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC));

        assertThat(client.botUsername()).isEqualTo("MyDemoBot");
        server.verify();
    }

    @Test
    void remoteLookupQueriesBotInfoWithServiceKeyAndCaches() {
        var builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://telegram-bot-service:8082/api/events/bot-info"))
                .andExpect(header("X-Service-Key", "pt-p-event-key"))
                .andRespond(withSuccess("{\"username\":\"RemotePortfolioBot\"}", MediaType.APPLICATION_JSON));

        var client = new TelegramBotProfileClient(
                new ObjectMapper(),
                "",
                "http://telegram-bot-service:8082/api/events",
                "pt-p-event-key",
                builder.build(),
                Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC));

        assertThat(client.botUsername()).isEqualTo("RemotePortfolioBot");
        assertThat(client.botUsername()).isEqualTo("RemotePortfolioBot");
        server.verify();
    }
}
