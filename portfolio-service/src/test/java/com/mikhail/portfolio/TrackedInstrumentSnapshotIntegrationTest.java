package com.mikhail.portfolio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "app.market-tracked.epoch=17c1ee97-25c8-41dd-915a-1715357dddf6",
        "app.market-tracked.read-key=pt-market-tracked-synthetic-only-fixture-key-20261204",
        "e1.telegram.workload-key=pt-tg-wl-synthetic-distinct-fixture-key-20261204",
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles"
})
@Testcontainers
class TrackedInstrumentSnapshotIntegrationTest {
    private static final String PATH = "/internal/market/tracked-instruments";
    private static final String HEADER = "X-Service-Key";
    private static final String KEY = "pt-market-tracked-synthetic-only-fixture-key-20261204";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired WebApplicationContext context;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate transaction;
    MockMvc http;

    @BeforeEach
    void setup() {
        http = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("DELETE FROM position").update();
    }

    @Test
    void emitsOnlyStableIdsAcrossOwnersAndDropsLastMembershipNotFirst() throws Exception {
        long first = portfolio();
        long second = portfolio();
        long instrument = security("SHADOWONE", "RUB");
        position(first, "SHADOWONE", "RUB");
        position(second, "SHADOWONE", "RUB");
        var snapshot = read();
        assertEquals(11, snapshot.size(), "no position, account or owner fields in the snapshot envelope");
        assertEquals(1, snapshot.path("schemaVersion").intValue());
        assertEquals("portfolio-legacy-securities-v1", snapshot.path("namespace").asText());
        assertEquals("17c1ee97-25c8-41dd-915a-1715357dddf6", snapshot.path("epoch").asText());
        assertEquals(0, snapshot.path("pageIndex").intValue());
        assertTrue(snapshot.path("complete").booleanValue());
        assertEquals(1, snapshot.path("totalCount").intValue());
        assertEquals(Long.toString(instrument), snapshot.path("ids").get(0).asText());
        assertEquals(digest(Long.toString(instrument)), snapshot.path("setDigest").asText());

        remove(first);
        var stillPresent = read();
        assertEquals(snapshot.path("ids"), stillPresent.path("ids"));
        assertEquals(snapshot.path("throughSeq"), stillPresent.path("throughSeq"));
        assertNotEquals(snapshot.path("snapshotId"), stillPresent.path("snapshotId"));
        assertFalse(Instant.parse(stillPresent.path("confirmedAsOf").asText())
                .isBefore(Instant.parse(snapshot.path("confirmedAsOf").asText())));

        remove(second);
        var empty = read();
        assertTrue(empty.path("ids").isEmpty());
        assertEquals(0, empty.path("totalCount").intValue());
        assertEquals(digest(), empty.path("setDigest").asText());
        assertEquals(stillPresent.path("throughSeq").longValue() + 1, empty.path("throughSeq").longValue());
    }

    @Test
    void rejectsCallerWithoutTheDedicatedWorkloadCredential() throws Exception {
        String jwt = register().path("accessToken").asText();
        http.perform(get(PATH)).andExpect(status().isUnauthorized());
        http.perform(get(PATH).header("Authorization", "Bearer " + jwt))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, "pt-tg-wl-synthetic-distinct-fixture-key-20261204"))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, KEY, KEY)).andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, KEY).header("Authorization", "Bearer " + jwt))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).param("ownerId", "1").header(HEADER, KEY)).andExpect(status().isBadRequest());
        assertTrue(read().path("complete").booleanValue());
    }

    @Test
    void unresolvedLegacyPositionIsNotReportedAsACompleteEmptySnapshot() throws Exception {
        long ownerPortfolio = portfolio();
        var baseline = read();
        position(ownerPortfolio, "SHADOWGAP", "RUB");
        http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ids").doesNotExist());
        security("SHADOWGAP", "USD");
        http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ids").doesNotExist());
        remove(ownerPortfolio);
        assertEquals(baseline.path("throughSeq"), read().path("throughSeq"));
    }

    @Test
    void portfolioRuntimePublishesButMarketRuntimeCannotReadVersionState() throws Exception {
        long portfolio = portfolio();
        long instrument = security("SHADOWROLE", "RUB");
        position(portfolio, "SHADOWROLE", "RUB");

        var publishedId = transaction.execute(status -> {
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertEquals("portfolio_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
            try {
                return read().path("ids").get(0).asText();
            } catch (Exception e) {
                throw new AssertionError("portfolio_runtime must be able to publish", e);
            }
        });
        assertEquals(Long.toString(instrument), publishedId);
        assertTrue(jdbc.sql("SELECT through_seq > 0 FROM legacy_tracked_snapshot_version")
                .query(Boolean.class).single());

        var denied = assertThrows(DataAccessException.class, () -> transaction.execute(status -> {
            jdbc.sql("SET LOCAL ROLE market_runtime").update();
            assertEquals("market_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
            // The approved compatibility window is still present; only the new state is off-limits.
            assertEquals("SHADOWROLE", jdbc.sql("SELECT ticker FROM position").query(String.class).single());
            var result = jdbc.sql("SELECT through_seq FROM legacy_tracked_snapshot_version").query(Long.class).single();
            status.setRollbackOnly();
            return result;
        }));
        assertEquals("42501", assertInstanceOf(SQLException.class, denied.getMostSpecificCause()).getSQLState());
    }

    private JsonNode read() throws Exception {
        return json.readTree(http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString());
    }

    private JsonNode register() throws Exception {
        return json.readTree(http.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"tracked-%s@example.com","password":"synth-pass-2026"}
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private long portfolio() throws Exception {
        var user = register();
        return json.readTree(http.perform(post("/api/portfolios").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + user.path("accessToken").asText())
                        .content("{\"name\":\"Synthetic shadow portfolio\",\"baseCurrency\":\"RUB\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").longValue();
    }

    private long security(String ticker, String currency) {
        return jdbc.sql("INSERT INTO securities (ticker, name, currency) VALUES (:ticker, :ticker, :currency) RETURNING id")
                .param("ticker", ticker).param("currency", currency).query(Long.class).single();
    }

    private void position(long portfolio, String ticker, String currency) {
        jdbc.sql("""
                INSERT INTO position (portfolio_id, ticker, quantity, average_price, currency)
                VALUES (:portfolio, :ticker, 2, 10, :currency)
                """).param("portfolio", portfolio).param("ticker", ticker).param("currency", currency).update();
    }

    private void remove(long portfolio) {
        jdbc.sql("DELETE FROM position WHERE portfolio_id = :portfolio").param("portfolio", portfolio).update();
    }

    private static String digest(String... ids) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        for (String id : ids) {
            var bytes = id.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return HexFormat.of().formatHex(hash.digest());
    }
}
