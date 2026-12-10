package com.mikhail.portfolio;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.common.marketdata.McftrReference;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.when;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url=", "app.events.enabled=false"})
@AutoConfigureMockMvc
class McftrReferenceHttpTest {
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @MockitoBean MarketDataClient market;

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
    }

    @Test
    void requiresLoginAndDegradesWhenMarketServiceUnconfigured() throws Exception {
        when(market.mcftrReference()).thenReturn(McftrReference.unavailable());
        mvc.perform(get("/api/market-reference/mcftr")).andExpect(status().isUnauthorized());
        String email = UUID.randomUUID() + "@fixture.invalid";
        long owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", email).query(Long.class).single();
        mvc.perform(get("/api/market-reference/mcftr").with(TestBrowserSession.seeded(owner, email)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.close").doesNotExist())
                .andExpect(jsonPath("$.source").value("МосБиржа (ИСС)"));
    }

    @Test
    void loggedInUserReceivesTheMarketReference() throws Exception {
        when(market.mcftrReference()).thenReturn(new McftrReference(true, "110", "10.00", "2026-12-08", McftrReference.SOURCE));
        String email = UUID.randomUUID() + "@fixture.invalid";
        long owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", email).query(Long.class).single();
        mvc.perform(get("/api/market-reference/mcftr").with(TestBrowserSession.seeded(owner, email)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.close").value("110"))
                .andExpect(jsonPath("$.changePercent").value("10.00"))
                .andExpect(jsonPath("$.date").value("2026-12-08"));
    }
}
