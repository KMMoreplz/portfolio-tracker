package com.mikhail.portfolio;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionDefinition;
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
import java.util.List;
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
        assertEquals(12, snapshot.size(), "no position, account or owner fields in the snapshot envelope");
        assertEquals(2, snapshot.path("schemaVersion").intValue());
        assertEquals("portfolio-verified-listings-v2", snapshot.path("namespace").asText());
        assertEquals("17c1ee97-25c8-41dd-915a-1715357dddf6", snapshot.path("epoch").asText());
        assertEquals(0, snapshot.path("pageIndex").intValue());
        assertTrue(snapshot.path("complete").booleanValue());
        assertEquals(1, snapshot.path("totalCount").intValue());
        assertEquals(key(instrument), snapshot.path("ids").get(0).asText());
        assertEquals(digest(key(instrument)), snapshot.path("setDigest").asText());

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
    void manualApiCreatesStableLocalMembershipWithoutGuessingExternalListing() throws Exception {
        var browser = register();
        var portfolio = json.readTree(http.perform(post("/api/portfolios").with(browser)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"manual\",\"baseCurrency\":\"RUB\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").longValue();
        http.perform(post("/api/portfolios/"+portfolio+"/positions").with(browser)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ticker\":\"NEWLOCAL\",\"quantity\":2,\"averagePrice\":10}"))
                .andExpect(status().isCreated());
        var subset = read();
        assertEquals(0, subset.path("totalCount").intValue());
        assertEquals(1, subset.path("unboundCount").intValue());
        long listing = security("BOUNDAPI","RUB");
        http.perform(post("/api/portfolios/"+portfolio+"/positions").with(browser)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ticker\":\"BOUNDAPI\",\"marketListingId\":"+listing+",\"quantity\":2,\"averagePrice\":10}"))
                .andExpect(status().isCreated());
        var mixed=read();
        assertEquals(1,mixed.path("unboundCount").intValue());
        assertEquals(key(listing),mixed.path("ids").get(0).asText());

    }

    @Test
    void attachesVerifiedListingToExistingPositionWithoutReplacingIt() throws Exception {
        var browser = register();
        long portfolio = json.readTree(http.perform(post("/api/portfolios").with(browser)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"binding\",\"baseCurrency\":\"RUB\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").longValue();
        String path = "/api/portfolios/" + portfolio + "/positions";
        long id = json.readTree(http.perform(post(path).with(browser).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticker\":\"BINDLATER\",\"quantity\":2,\"averagePrice\":10}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").longValue();
        assertEquals(1, read().path("unboundCount").intValue());

        long verified = security("BINDLATER", "RUB");
        long other = security("ANOTHER", "RUB");
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path + "/" + id).with(browser)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"marketListingId\":" + other + ",\"quantity\":3,\"averagePrice\":10}"))
                .andExpect(status().isBadRequest());
        http.perform(get(path + "/" + id).with(browser)).andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(2));
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path + "/" + id).with(browser)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"marketListingId\":" + verified + ",\"quantity\":2,\"averagePrice\":10}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        var reconciled = read();
        assertEquals(0, reconciled.path("unboundCount").intValue());
        assertEquals(key(verified), reconciled.path("ids").get(0).asText());
    }

    @Test
    void rejectsCallerWithoutTheDedicatedWorkloadCredential() throws Exception {
        var browser = register();
        http.perform(get(PATH)).andExpect(status().isUnauthorized());
        http.perform(get(PATH).with(browser))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, "pt-tg-wl-synthetic-distinct-fixture-key-20261204"))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, KEY, KEY)).andExpect(status().isUnauthorized());
        http.perform(get(PATH).header(HEADER, KEY).header("Authorization", "Bearer unused-fixture-value"))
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
                .andExpect(jsonPath("$.ids").doesNotExist())
                .andExpect(jsonPath("$.reason").value("LEGACY_BINDING_REQUIRED"));
        security("SHADOWGAP", "USD");
        http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ids").doesNotExist())
                .andExpect(jsonPath("$.reason").value("LEGACY_BINDING_REQUIRED"));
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
        assertEquals(key(instrument), publishedId);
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

    @Test
    void committedRevisionProducesOneVersionedSignalWithoutPrivateData() throws Exception {
        var baseline = read();
        long portfolio = portfolio();
        security("OUTBOXONE", "RUB");
        position(portfolio, "OUTBOXONE", "RUB");

        var snapshot = transaction.execute(status -> {
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertEquals("portfolio_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
            return readUnchecked();
        });
        long sequence = snapshot.path("throughSeq").longValue();
        assertEquals(baseline.path("throughSeq").longValue() + 1, sequence);
        var events = outbox(sequence);
        assertEquals(1, events.size(), "a committed revision must have exactly one durable signal");
        var signal = events.getFirst();
        assertEquals("tracked-instruments-changed.v1", signal.topic());
        assertEquals("portfolio-verified-listings-v2:" + snapshot.path("epoch").asText(), signal.key());
        var payload = json.readTree(signal.payload());
        assertEquals(9, payload.size());
        assertEquals(1, payload.path("schemaVersion").intValue());
        assertEquals(signal.id().toString(), payload.path("eventId").asText());
        assertEquals(snapshot.path("namespace"), payload.path("namespace"));
        assertEquals(snapshot.path("epoch"), payload.path("epoch"));
        assertEquals(snapshot.path("throughSeq"), payload.path("throughSeq"));
        assertEquals(snapshot.path("snapshotId"), payload.path("correlationId"));
        assertEquals("live", payload.path("mode").asText());
        assertEquals(Instant.parse(snapshot.path("confirmedAsOf").asText()),
                Instant.parse(payload.path("confirmedAsOf").asText()));
        assertEquals(snapshot.path("setDigest"), payload.path("setDigest"));

        assertEquals(sequence, read().path("throughSeq").longValue());
        assertEquals(List.of(signal), outbox(sequence));

        long unresolved = portfolio();
        position(unresolved, "OUTBOXUNKNOWN", "RUB");
        http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isServiceUnavailable());
        assertEquals(sequence, persistedSequence());
        assertTrue(outbox(sequence + 1).isEmpty());
    }

    @Test
    void rollingBackConfirmedRevisionAlsoRollsBackItsOutboxSignal() throws Exception {
        long prior = read().path("throughSeq").longValue();
        long portfolio = portfolio();
        security("OUTBOXROLLBACK", "RUB");
        position(portfolio, "OUTBOXROLLBACK", "RUB");
        var independent = new TransactionTemplate(transaction.getTransactionManager());
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        transaction.executeWithoutResult(status -> {
            var snapshot = readUnchecked();
            assertEquals(prior + 1, snapshot.path("throughSeq").longValue());
            assertEquals(prior + 1, persistedSequence());
            assertEquals(1, outbox(prior + 1).size());
            independent.executeWithoutResult(reader -> {
                assertEquals(prior, persistedSequence());
                assertTrue(outbox(prior + 1).isEmpty());
            });
            status.setRollbackOnly();
        });
        assertEquals(prior, persistedSequence());
        assertTrue(outbox(prior + 1).isEmpty());
        assertEquals(prior + 1, read().path("throughSeq").longValue());
        assertEquals(1, outbox(prior + 1).size());
    }

    @Test
    void failedInsertDoesNotAdvanceTheCommittedVersion() throws Exception {
        var baseline = read();
        long prior = baseline.path("throughSeq").longValue();
        long portfolio = portfolio();
        security("OUTBOXCOLLISION", "RUB");
        position(portfolio, "OUTBOXCOLLISION", "RUB");

        // The uniqueness constraint fails only at the outbox insert, after the version update.
        var previous = outbox(prior).getFirst();
        UUID collision = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO portfolio_outbox (event_id, topic, partition_key, aggregate_sequence, payload)
                VALUES (:id, :topic, :key, :sequence, 'fixture')
                """).param("id", collision).param("topic", previous.topic()).param("key", previous.key())
                .param("sequence", prior + 1).update();
        var failure = assertThrows(ServletException.class, this::read);
        var duplicate = assertInstanceOf(DuplicateKeyException.class, failure.getCause());
        var sql = assertInstanceOf(PSQLException.class, duplicate.getMostSpecificCause());
        assertEquals("23505", sql.getSQLState());
        assertEquals("portfolio_outbox_topic_key_sequence", sql.getServerErrorMessage().getConstraint());
        assertEquals(prior, persistedSequence());
        assertEquals(collision, outbox(prior + 1).getFirst().id());

        jdbc.sql("DELETE FROM portfolio_outbox WHERE event_id = :id").param("id", collision).update();
        assertEquals(prior + 1, read().path("throughSeq").longValue());
        var events = outbox(prior + 1);
        assertEquals(1, events.size());
        assertNotEquals(collision, events.getFirst().id());
    }

    @Test
    void firstSnapshotIsBootstrapAndOutboxPermissionsProtectTheSignal() throws Exception {
        // Reset only the proof fixture, to exercise first confirmation independently of test order.
        jdbc.sql("DELETE FROM portfolio_outbox").update();
        jdbc.sql("""
                UPDATE legacy_tracked_snapshot_version
                SET epoch = NULL, through_seq = 0, set_digest = NULL, last_confirmed_at = NULL
                """).update();

        var empty = read();
        assertEquals(0, empty.path("totalCount").intValue());
        assertEquals(1, empty.path("throughSeq").longValue());
        var signals = outbox(1);
        assertEquals(1, signals.size());
        assertEquals("bootstrap", json.readTree(signals.getFirst().payload()).path("mode").asText());

        assertDenied("SET LOCAL ROLE market_runtime", "market_runtime",
                () -> jdbc.sql("SELECT event_id FROM portfolio_outbox").query(UUID.class).list());
        assertDenied("SET LOCAL ROLE portfolio_runtime", "portfolio_runtime",
                () -> jdbc.sql("UPDATE portfolio_outbox SET payload = '{}'").update());
        assertEquals(signals, outbox(1));
    }

    private void assertDenied(String setRoleSql, String role, Runnable attempt) {
        var denied = assertThrows(DataAccessException.class, () -> transaction.executeWithoutResult(status -> {
            jdbc.sql(setRoleSql).update();
            assertEquals(role, jdbc.sql("SELECT current_user").query(String.class).single());
            try {
                attempt.run();
            } finally {
                status.setRollbackOnly();
            }
        }));
        assertEquals("42501", assertInstanceOf(SQLException.class, denied.getMostSpecificCause()).getSQLState());
    }

    private record OutboxRow(UUID id, String topic, String key, String payload) {}

    private List<OutboxRow> outbox(long sequence) {
        assertTrue(jdbc.sql("SELECT to_regclass('public.portfolio_outbox') IS NOT NULL").query(Boolean.class).single(),
                "confirmed tracked revisions need a durable portfolio_outbox");
        return jdbc.sql("SELECT event_id, topic, partition_key, payload FROM portfolio_outbox WHERE aggregate_sequence = :sequence")
                .param("sequence", sequence)
                .query((rs, row) -> new OutboxRow(rs.getObject("event_id", UUID.class), rs.getString("topic"),
                        rs.getString("partition_key"), rs.getString("payload"))).list();
    }

    private long persistedSequence() {
        return jdbc.sql("SELECT through_seq FROM legacy_tracked_snapshot_version").query(Long.class).single();
    }

    private JsonNode readUnchecked() {
        try {
            return read();
        } catch (Exception e) {
            throw new AssertionError("snapshot request failed", e);
        }
    }

    private JsonNode read() throws Exception {
        return json.readTree(http.perform(get(PATH).header(HEADER, KEY)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString());
    }

    private TestBrowserSession register() throws Exception {
        return TestBrowserSession.registerAndLogin(http, "tracked-" + UUID.randomUUID() + "@example.invalid");
    }

    private long portfolio() throws Exception {
        var user = register();
        return json.readTree(http.perform(post("/api/portfolios").contentType(MediaType.APPLICATION_JSON)
                        .with(user)
                        .content("{\"name\":\"Synthetic shadow portfolio\",\"baseCurrency\":\"RUB\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").longValue();
    }

    private long security(String ticker, String currency) {
        return jdbc.sql("""
                INSERT INTO position_market_listing(ticker,venue,source_name,external_id,issue_isin,trading_class,instrument_kind,currency,evidence_ref)
                VALUES (:ticker,'MOEX','t-invest','uid','RU0009029540','TQBR','share',:currency,'fixture:verified') RETURNING id
                """).param("ticker",ticker).param("currency",currency).query(Long.class).single();
    }

    private String key(long listing) {
        return jdbc.sql("SELECT id::text || '@' || encode(sha256(convert_to(jsonb_build_array(ticker,venue,source_name,external_id,issue_isin,trading_class,instrument_kind,currency)::text,'UTF8')),'hex') FROM position_market_listing WHERE id=:id")
                .param("id",listing).query(String.class).single();
    }

    private void position(long portfolio, String ticker, String currency) {
        jdbc.sql("""
                INSERT INTO position (portfolio_id, ticker, quantity, average_price, currency, market_listing_id)
                VALUES (:portfolio, :ticker, 2, 10, :currency,(SELECT id FROM position_market_listing WHERE ticker=:ticker AND currency=:currency))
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
