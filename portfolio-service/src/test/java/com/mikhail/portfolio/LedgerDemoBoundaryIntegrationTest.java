package com.mikhail.portfolio;

import com.mikhail.portfolio.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"app.ledger-demo.enabled=true", "notifications.webhook-url=", "app.market-data.base-url="})
@AutoConfigureMockMvc
class LedgerDemoBoundaryIntegrationTest {
    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtService jwt;
    private String bearer;
    private long portfolio;
    private long position;
    private long transaction;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @BeforeEach
    void seedLegacyTarget() {
        var email = java.util.UUID.randomUUID() + "@fixture.invalid";
        long owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'test') RETURNING id")
                .param("email", email).query(Long.class).single();
        portfolio = jdbc.sql("INSERT INTO portfolio (owner_id, name) VALUES (:owner, 'fixture') RETURNING id")
                .param("owner", owner).query(Long.class).single();
        position = jdbc.sql("""
                INSERT INTO position (portfolio_id, ticker, quantity, average_price)
                VALUES (:portfolio, 'OLD', 1, 10) RETURNING id
                """).param("portfolio", portfolio).query(Long.class).single();
        transaction = jdbc.sql("""
                INSERT INTO transactions (portfolio_id, type, ticker, quantity, price, currency, executed_at)
                VALUES (:portfolio, 'BUY', 'OLD', 1, 10, 'RUB', now()) RETURNING id
                """).param("portfolio", portfolio).query(Long.class).single();
        bearer = "Bearer " + jwt.issueToken(email, owner);
    }

    @ParameterizedTest
    @CsvSource({"POST,positions", "PUT,positions", "DELETE,positions",
            "POST,transactions", "PUT,transactions", "DELETE,transactions"})
    void deniesAuthenticatedLegacyWrites(String method, String route) throws Exception {
        boolean positions = route.equals("positions");
        String path = "/api/portfolios/" + portfolio + "/" + route
                + (method.equals("POST") ? "" : "/" + (positions ? position : transaction));
        String ticker = method.equals("POST") ? "NEW" : "OLD";
        String body = positions ? """
                {"ticker":"%s","quantity":3,"averagePrice":10}
                """.formatted(ticker) : """
                {"ticker":"%s","type":"BUY","quantity":3,"price":10}
                """.formatted(ticker);
        var before = state();
        mvc.perform(request(HttpMethod.valueOf(method), path)
                        .header("Authorization", bearer).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        assertThat(state()).isEqualTo(before);
    }

    private java.util.List<?> state() {
        return java.util.List.of(
                jdbc.sql("SELECT * FROM position WHERE portfolio_id = :id ORDER BY id").param("id", portfolio).query().listOfRows(),
                jdbc.sql("SELECT * FROM transactions WHERE portfolio_id = :id ORDER BY id").param("id", portfolio).query().listOfRows(),
                jdbc.sql("SELECT * FROM ledger_operation ORDER BY id").query().listOfRows());
    }

    @Test
    void deniesAuthenticatedThymeleafDashboard() throws Exception {
        mvc.perform(request(HttpMethod.GET, "/").header("Authorization", bearer)).andExpect(status().isForbidden());
    }
}
