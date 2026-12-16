package com.mikhail.portfolio;

import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles",
        "notifications.webhook-url=",
        "app.market-data.base-url=",
        "app.events.enabled=false"
})
@AutoConfigureMockMvc
class LedgerAccountControllerIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");

    private static final LocalDate DAY = LocalDate.of(2026, 2, 10);

    @Autowired JdbcClient jdbc;
    @Autowired BrokerLedgerService brokerLedger;
    @Autowired BrokerLedgerObservationStore observations;
    @Autowired ObjectMapper objectMapper;
    @Autowired MockMvc mvc;
    @MockitoBean MarketDataClient market;

    private long owner;
    private long otherOwner;
    private TestBrowserSession browser;
    private TestBrowserSession otherBrowser;

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry registry) {
        try (var conn = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    DO $$ BEGIN
                        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'portfolio_runtime') THEN CREATE ROLE portfolio_runtime; END IF;
                        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'market_runtime') THEN CREATE ROLE market_runtime; END IF;
                    END $$;
                    """);
        } catch (Exception e) {
            throw new IllegalStateException("PostgreSQL roles setup failed", e);
        }
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
    }

    @BeforeEach
    void seed() {
        String email = UUID.randomUUID() + "@fixture.invalid";
        String otherEmail = UUID.randomUUID() + "@other.invalid";
        owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", email).query(Long.class).single();
        otherOwner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", otherEmail).query(Long.class).single();
        browser = TestBrowserSession.seeded(owner, email);
        otherBrowser = TestBrowserSession.seeded(otherOwner, otherEmail);
        when(market.isConfigured()).thenReturn(true);
    }

    @Test
    void manualAccountLifecycleOperationsAndOwnerIsolation() throws Exception {
        mvc.perform(post("/api/ledger-accounts").with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"BROKER\"}"))
                .andExpect(status().isBadRequest());

        String createdJson = mvc.perform(post("/api/ledger-accounts").with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.mode").value("MANUAL"))
                .andReturn().getResponse().getContentAsString();
        UUID accountId = UUID.fromString(objectMapper.readTree(createdJson).get("accountId").asString());

        mvc.perform(get("/api/ledger-accounts/{id}", accountId).with(otherBrowser))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/ledger-accounts/{id}/operations", accountId).with(otherBrowser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"DEPOSIT\",\"currency\":\"RUB\",\"amount\":\"1000\",\"date\":\"2026-02-01\"}"))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/ledger-accounts/{id}/operations", accountId).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"DEPOSIT\",\"currency\":\"RUB\",\"amount\":\"50000\",\"date\":\"2026-02-01\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.operationId").isNotEmpty());

        mvc.perform(post("/api/ledger-accounts/{id}/operations", accountId).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"kind":"BUY","ticker":"E8TEST","instrumentName":"E8 Test Share",
                                 "currency":"RUB","quantity":"10","unitPrice":"300","date":"2026-02-05","feeAmount":"30"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.instrumentId").isNumber());

        mvc.perform(post("/api/ledger-accounts/{id}/operations", accountId).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"kind":"DIVIDEND","ticker":"E8TEST","currency":"RUB","amount":"250","date":"2026-02-08"}
                                """))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/ledger-accounts/{id}/operations", accountId).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"kind":"SELL","ticker":"E8TEST","currency":"RUB","quantity":"20","unitPrice":"310","date":"2026-02-09"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Sale exceeds recorded holdings"));

        mvc.perform(get("/api/ledger-accounts/{id}", accountId).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("MANUAL"))
                .andExpect(jsonPath("$.firstFactDay").value("2026-02-01"))
                .andExpect(jsonPath("$.operationsCount").value(3))
                .andExpect(jsonPath("$.positions[0].ticker").value("E8TEST"))
                .andExpect(jsonPath("$.positions[0].quantityStatus").value("ESTABLISHED"))
                .andExpect(jsonPath("$.positions[0].quantity").value("10"))
                .andExpect(jsonPath("$.cash[0].currency").value("RUB"))
                .andExpect(jsonPath("$.cash[0].confirmedTotal").value("47220"));

        mvc.perform(get("/api/ledger-accounts/{id}/operations", accountId).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].source").value("MANUAL"))
                .andExpect(jsonPath("$[0].kind").value("DIVIDEND"));
    }

    @Test
    void brokerAccountBlocksDirectEditsAndResolvesConflictWithAuditAndRebalanceUnblock() throws Exception {
        UUID brokerAccount = UUID.randomUUID();
        UUID brokerLedgerId = UUID.randomUUID();
        String extRef = "ext-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", brokerAccount).param("owner", owner).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", brokerLedgerId).param("account", brokerAccount).update();
        jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, 't-invest', 'SANDBOX')")
                .param("ledger", brokerLedgerId).update();
        jdbc.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:ledger, :ref)")
                .param("ledger", brokerLedgerId).param("ref", extRef).update();

        long sber = jdbc.sql("INSERT INTO securities (ticker, isin, name, currency) VALUES ('SBER8', 'RU0009029540', 'Sber8', 'RUB') RETURNING id")
                .query(Long.class).single();
        var scope = new BrokerLedgerObservationStore.Scope("t-invest", BrokerLedgerObservationStore.Environment.SANDBOX, extRef);

        var depRef = new BrokerLedgerObservationStore.ExternalRef("CASH_TX", "dep-" + owner);
        var depObs = observations.append(owner, brokerAccount, scope, new BrokerLedgerObservationStore.Input(
                "GetOperations", "secret-request-context", "EXECUTED", DAY.minusDays(2).toString(),
                "json", "RAW_PAYLOAD_DO_NOT_LEAK".getBytes(StandardCharsets.UTF_8),
                Optional.of(new BrokerLedgerObservationStore.OriginalPayment("RUB", "50000")), Set.of(depRef)));
        brokerLedger.confirm(owner, brokerAccount,
                new BrokerLedgerService.Evidence(UUID.randomUUID(), depObs, "confirmed deposit", List.of(depRef)),
                new BrokerLedgerService.CashFact(BrokerLedgerService.CashKind.DEPOSIT,
                        new Cash("RUB", new BigDecimal("50000"), DAY.minusDays(2))),
                List.of(new BrokerLedgerService.Origin(BrokerLedgerService.Component.CASH, depObs,
                        BrokerLedgerService.OriginMode.OBSERVED, "payment", null, null)));

        var buyRef = new BrokerLedgerObservationStore.ExternalRef("EXECUTION", "buy-" + owner);
        var buyObs = observations.append(owner, brokerAccount, scope, new BrokerLedgerObservationStore.Input(
                "GetOperations", "secret-request-context-buy", "EXECUTED", DAY.minusDays(1).toString(),
                "json", "RAW_BUY_PAYLOAD_SECRET".getBytes(StandardCharsets.UTF_8),
                Optional.of(new BrokerLedgerObservationStore.OriginalPayment("RUB", "-30000")), Set.of(buyRef)));
        UUID buyOpId = brokerLedger.confirm(owner, brokerAccount,
                new BrokerLedgerService.Evidence(UUID.randomUUID(), buyObs, "confirmed buy", List.of(buyRef)),
                new BrokerLedgerService.Buy(new Purchase(sber, new BigDecimal("100"), new BigDecimal("300"), "RUB",
                        DAY.minusDays(1), new Cash("RUB", new BigDecimal("-30000"), DAY.minusDays(1)), Optional.empty())),
                List.of(
                        new BrokerLedgerService.Origin(BrokerLedgerService.Component.CASH, buyObs,
                                BrokerLedgerService.OriginMode.OBSERVED, "payment", null, null),
                        new BrokerLedgerService.Origin(BrokerLedgerService.Component.INSTRUMENT, buyObs,
                                BrokerLedgerService.OriginMode.DERIVED, "quantity", "fixture:v1", "100")));

        var conflictRef = new BrokerLedgerObservationStore.ExternalRef("ORDER", "ambiguous-" + owner);
        var conflictObs = observations.append(owner, brokerAccount, scope, new BrokerLedgerObservationStore.Input(
                "GetOperationsByCursor", "INTERNAL_AUTH_REQUEST_CONTEXT_SECRET", "PENDING_CHECK",
                DAY.toString(), "json", "INTERNAL_RAW_BYTES_SECRET".getBytes(StandardCharsets.UTF_8),
                Optional.of(new BrokerLedgerObservationStore.OriginalPayment("RUB", "-30000")), Set.of(conflictRef)));
        UUID conflictDecisionId = brokerLedger.reviewUnresolved(owner, brokerAccount,
                new BrokerLedgerService.Evidence(UUID.randomUUID(), conflictObs,
                        "Две записи брокера ссылаются на одну сделку SBER8", List.of(conflictRef)),
                BrokerLedgerService.Status.CONFLICT, null, sber, DAY.minusDays(1), List.of(buyOpId));

        UUID runId = UUID.randomUUID();
        jdbc.sql("INSERT INTO broker_import_run_identity (run_id, account_id, generation) VALUES (:run, :account, 1)")
                .param("run", runId).param("account", brokerAccount).update();
        jdbc.sql("INSERT INTO broker_import_job (run_id, account_id, source_step, reviewed_through, reviewed_pending, reviewed_conflicts) VALUES (:run, :account, 'COMPLETE', 1, 0, 0)")
                .param("run", runId).param("account", brokerAccount).update();
        jdbc.sql("INSERT INTO broker_import_run (run_id, account_id, generation, status, reason) VALUES (:run, :account, 1, 'applied', 'applied')")
                .param("run", runId).param("account", brokerAccount).update();
        jdbc.sql("INSERT INTO broker_import_reconciliation (run_id, status, reason, compared, mismatches, last_success) VALUES (:run, 'success', 'reconciled', 2, 0, now())")
                .param("run", runId).update();

        // Direct writes on BROKER account are forbidden / rejected
        mvc.perform(post("/api/ledger-accounts/{id}/operations", brokerAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"DEPOSIT\",\"currency\":\"RUB\",\"amount\":\"1000\",\"date\":\"2026-02-09\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/ledger-accounts/{id}/operations/{op}/revisions", brokerAccount, buyOpId).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"commandId\":\"%s\",\"expectedVersion\":\"%s\",\"action\":\"CANCEL\",\"reason\":\"nope\"}".formatted(UUID.randomUUID(), buyOpId)))
                .andExpect(status().isNotFound());

        // Foreign access to conflicts returns 404
        mvc.perform(get("/api/ledger-accounts/{id}/conflicts", brokerAccount).with(otherBrowser))
                .andExpect(status().isNotFound());

        String conflictsJson = mvc.perform(get("/api/ledger-accounts/{id}/conflicts", brokerAccount).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openCount").value(1))
                .andExpect(jsonPath("$.decisions[0].decisionId").value(conflictDecisionId.toString()))
                .andExpect(jsonPath("$.decisions[0].resolvable").value(true))
                .andExpect(jsonPath("$.decisions[0].candidates[0].operationId").value(buyOpId.toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(conflictsJson)
                .doesNotContain("INTERNAL_RAW_BYTES_SECRET")
                .doesNotContain("INTERNAL_AUTH_REQUEST_CONTEXT_SECRET")
                .doesNotContain("secret-request-context");

        // Setup rebalance target and verify blocked while conflict open
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", brokerAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40,\"deviationThresholdPp\":5,\"minAmountRub\":1000}"))
                .andExpect(status().isOk());
        var sberPrice = new BigDecimal("300");
        when(market.issueHistory(eq("SBER8"), eq("RU0009029540"), any(), any())).thenReturn(Optional.of(List.of(
                new MarketDataCandle(DAY, sberPrice, sberPrice, sberPrice, sberPrice, 100L, "RUB", "t-invest",
                        new InstrumentIdentity("sber8", "sber8", null, "RU0009029540", "TQBR", "share"),
                        null, Instant.now(), sberPrice))));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("broker_import_partial"));

        // Missing basis leaves conflict OPEN
        mvc.perform(post("/api/ledger-accounts/{id}/conflicts/{decision}/resolve", brokerAccount, conflictDecisionId)
                        .with(browser).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operationId\":\"%s\",\"basis\":\"   \"}".formatted(buyOpId)))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/ledger-accounts/{id}/conflicts", brokerAccount).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openCount").value(1));

        // Valid resolution resolves gap, preserves history & unblocks rebalance
        mvc.perform(post("/api/ledger-accounts/{id}/conflicts/{decision}/resolve", brokerAccount, conflictDecisionId)
                        .with(browser).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operationId\":\"%s\",\"basis\":\"Подтверждено отчётом брокера #1\"}".formatted(buyOpId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.resolvedConflictId").value(conflictDecisionId.toString()));

        mvc.perform(get("/api/ledger-accounts/{id}/conflicts", brokerAccount).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openCount").value(0))
                .andExpect(jsonPath("$.decisions[0].resolved").value(true))
                .andExpect(jsonPath("$.decisions[0].resolution.operationId").value(buyOpId.toString()))
                .andExpect(jsonPath("$.decisions[0].resolution.basis").value("Подтверждено отчётом брокера #1"));

        // Repeated resolve fails with 409
        mvc.perform(post("/api/ledger-accounts/{id}/conflicts/{decision}/resolve", brokerAccount, conflictDecisionId)
                        .with(browser).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operationId\":\"%s\",\"basis\":\"Повтор\"}".formatted(buyOpId)))
                .andExpect(status().isConflict());

        // Rebalance is now unblocked
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("action_required"));

        // Verify original broker observation & operation untouched
        String storedObsMethod = jdbc.sql("SELECT source_method FROM ledger_broker_observation WHERE id = :id")
                .param("id", buyObs).query(String.class).single();
        assertThat(storedObsMethod).isEqualTo("GetOperations");
    }
}
