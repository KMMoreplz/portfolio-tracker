package com.mikhail.portfolio;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles",
        "notifications.webhook-url=",
        "app.market-data.base-url=",
        "app.events.enabled=false"
})
@AutoConfigureMockMvc
class RebalanceApiIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");

    private static final LocalDate DAY = LocalDate.of(2026, 2, 10);

    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    @Autowired BrokerLedgerService brokerLedger;
    @Autowired BrokerLedgerObservationStore observations;
    @Autowired MockMvc mvc;
    @MockitoBean MarketDataClient market;
    @MockitoBean com.mikhail.portfolio.broker.BrokerConnections brokerConnections;

    private long owner;
    private long otherOwner;
    private UUID account;
    private UUID otherAccount;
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
            throw new IllegalStateException("Не удалось подготовить роли PostgreSQL для теста", e);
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
        account = ledger.openManualAccount(owner).accountId();
        otherAccount = ledger.openManualAccount(otherOwner).accountId();
        when(market.isConfigured()).thenReturn(true);
    }

    @Test
    void databaseRolesIsolateRebalanceTargetAndTriggerBlocksCrossOwnerRow() {
        var ds = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
        var client = JdbcClient.create(ds);
        var tx = new TransactionTemplate(new JdbcTransactionManager(ds));

        assertThat(client.sql("""
                SELECT privilege_type FROM information_schema.role_table_grants
                WHERE table_schema = 'public' AND table_name = 'rebalance_target' AND grantee = 'portfolio_runtime'
                """).query(String.class).list())
                .containsExactlyInAnyOrder("SELECT", "INSERT", "UPDATE", "DELETE");

        assertThat(client.sql("SELECT has_table_privilege('market_runtime', 'public.rebalance_target', 'SELECT,INSERT,UPDATE,DELETE')")
                .query(Boolean.class).single()).isFalse();

        tx.executeWithoutResult(status -> {
            client.sql("SET LOCAL ROLE portfolio_runtime").update();
            client.sql("""
                    INSERT INTO rebalance_target(account_id, owner_id, equity_percent, bond_percent, deviation_threshold_pp, min_amount_rub)
                    VALUES (:account, :owner, 65, 35, 4.00, 500.00)
                    """).param("account", account).param("owner", owner).update();
            Integer eq = client.sql("SELECT equity_percent FROM rebalance_target WHERE account_id = :account")
                    .param("account", account).query(Integer.class).single();
            assertThat(eq).isEqualTo(65);
            client.sql("UPDATE rebalance_target SET equity_percent = 70, bond_percent = 30 WHERE account_id = :account")
                    .param("account", account).update();
            client.sql("DELETE FROM rebalance_target WHERE account_id = :account")
                    .param("account", account).update();
        });

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            client.sql("SET LOCAL ROLE market_runtime").update();
            client.sql("SELECT count(*) FROM rebalance_target").query(Long.class).single();
        })).hasRootCauseInstanceOf(PSQLException.class)
                .satisfies(ex -> {
                    Throwable cause = ex;
                    while (cause.getCause() != null) cause = cause.getCause();
                    assertThat(((PSQLException) cause).getSQLState()).isEqualTo("42501");
                });

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            client.sql("SET LOCAL ROLE portfolio_runtime").update();
            client.sql("""
                    INSERT INTO rebalance_target(account_id, owner_id, equity_percent, bond_percent, deviation_threshold_pp, min_amount_rub)
                    VALUES (:account, :owner, 60, 40, 5.00, 1000.00)
                    """).param("account", account).param("owner", otherOwner).update();
        })).hasRootCauseInstanceOf(PSQLException.class)
                .satisfies(ex -> {
                    Throwable cause = ex;
                    while (cause.getCause() != null) cause = cause.getCause();
                    assertThat(((PSQLException) cause).getSQLState()).isEqualTo("23503");
                });
    }

    @Test
    void enforcesAuthCsrfValidationAndOwnerIsolation404() throws Exception {
        UUID missingAccount = UUID.randomUUID();
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance/target", account))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account))
                .andExpect(status().isUnauthorized());

        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", account)
                        .session(browser.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40,\"deviationThresholdPp\":5,\"minAmountRub\":1000}"))
                .andExpect(status().isForbidden());

        // Foreign and nonexistent accounts MUST return identical 404.
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance/target", otherAccount).with(browser))
                .andExpect(status().isNotFound()).andExpect(content().string(""));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance/target", missingAccount).with(browser))
                .andExpect(status().isNotFound()).andExpect(content().string(""));
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", otherAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", otherAccount).with(browser))
                .andExpect(status().isNotFound());

        // Validation: sum != 100, negative threshold/minAmount, future asOf, negative budget.
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", account).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":30,\"deviationThresholdPp\":5,\"minAmountRub\":1000}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", account).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40,\"deviationThresholdPp\":-1,\"minAmountRub\":1000}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser)
                        .param("asOf", LocalDate.now().plusDays(2).toString()))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser)
                        .param("budgetRub", "-10"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void targetPersistenceDoesNotAlterLedgerAndEvaluatesMultiAssetMultiCurrencyWithLots() throws Exception {
        long sber = insertSecurity("SBER", "RU0009029540", "RUB");
        long ofz = insertSecurity("OFZ", "RU000A1038V6", "RUB");
        long aapl = insertSecurity("AAPL", "US0378331005", "USD");

        ledger.recordDeposit(owner, account, cash("150000", -3));
        ledger.recordPurchase(owner, account, new Purchase(sber, bd("200"), bd("300"), "RUB", DAY.minusDays(2),
                cash("-60000", -2), Optional.empty()));
        ledger.recordPurchase(owner, account, new Purchase(aapl, bd("10"), bd("20"), "USD", DAY.minusDays(2),
                new Cash("USD", bd("-200"), DAY.minusDays(2)), Optional.empty()));
        ledger.recordBondTrade(owner, account, new BondTrade(true, ofz, bd("20"), new Nominal("RUB", bd("1000")),
                DAY.minusDays(2), DAY.minusDays(2), cash("-20000", -2), Optional.empty(), Optional.empty()));
        ledger.recordDeposit(owner, account, new Cash("USD", bd("200"), DAY.minusDays(2)));
        ledger.recordWithdrawal(owner, account, cash("-60000", -2));

        long opsBefore = jdbc.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single();

        mvc.perform(get("/api/ledger-accounts/{id}/rebalance/target", account).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));

        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", account).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40,\"deviationThresholdPp\":5.00,\"minAmountRub\":1000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.equityPercent").value(60))
                .andExpect(jsonPath("$.bondPercent").value(40));

        assertThat(jdbc.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single()).isEqualTo(opsBefore);

        stubShareHistory("SBER", "RU0009029540", "RUB", "t-invest", "TQBR", "300");
        stubShareHistory("AAPL", "US0378331005", "USD", "t-invest", "SPBXM", "20");
        stubBondHistory("OFZ", "RU000A1038V6", "98", "1000", "20");
        when(market.exchangeRates(Set.of(DAY), Set.of(Currency.USD)))
                .thenReturn(List.of(new FxRate(Currency.USD, DAY, DAY, "cbr", BigDecimal.ONE, new BigDecimal("100"), "CBR_XML_DAILY_DATE_REQ")));

        // Equity = 60k + 20k = 80k (80%), Bond = 20k (20%), FreeCash = 10k.
        var ofzIdentity = new InstrumentIdentity("OFZ", null, null, "RU000A1038V6", "TQOB", "bond");
        when(market.instrumentInfo("OFZ", "RU000A1038V6"))
                .thenReturn(Optional.of(new InstrumentInfo("OFZ", "OFZ", "RU000A1038V6", "RUB", 1, "moex-iss", ofzIdentity)));

        // CONTRIBUTION with default freeCash (10_000 RUB) + lot calculation for OFZ:
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser)
                        .param("mode", "CONTRIBUTION")
                        .param("asOf", DAY.toString())
                        .param("ticker", "OFZ")
                        .param("isin", "RU000A1038V6"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("partial_alignment"))
                .andExpect(jsonPath("$.equityValueRub").value(80000))
                .andExpect(jsonPath("$.bondValueRub").value(20000))
                .andExpect(jsonPath("$.securitiesValueRub").value(100000))
                .andExpect(jsonPath("$.freeCashRub").value(10000))
                .andExpect(jsonPath("$.totalAccountValueRub").value(110000))
                .andExpect(jsonPath("$.budgetFromFreeCash").value(true))
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='BOND')].amountRub").value(org.hamcrest.Matchers.contains(10000.0)))
                .andExpect(jsonPath("$.instrumentEstimate.confirmed").value(true))
                .andExpect(jsonPath("$.instrumentEstimate.action").value("BUY"))
                .andExpect(jsonPath("$.instrumentEstimate.lots").value(10))
                .andExpect(jsonPath("$.instrumentEstimate.quantity").value(10));

        // TRANSFER mode with SBER sell lots (lotSize = 10, price = 300 => 3000 RUB/lot, recommended sell = 20_000 => 6 lots = 60 shares = 18_000 RUB).
        var sberIdentity = new InstrumentIdentity("uid-SBER", "uid-SBER", null, "RU0009029540", "TQBR", "share");
        when(market.instrumentInfo("SBER", "RU0009029540"))
                .thenReturn(Optional.of(new InstrumentInfo("SBER", "Sberbank", "RU0009029540", "RUB", 10, "t-invest", sberIdentity)));

        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser)
                        .param("mode", "TRANSFER")
                        .param("asOf", DAY.toString())
                        .param("ticker", "SBER")
                        .param("isin", "RU0009029540"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("action_required"))
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='EQUITY')].action").value(org.hamcrest.Matchers.contains("SELL")))
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='EQUITY')].amountRub").value(org.hamcrest.Matchers.contains(20000.0)))
                .andExpect(jsonPath("$.instrumentEstimate.action").value("SELL"))
                .andExpect(jsonPath("$.instrumentEstimate.lots").value(6))
                .andExpect(jsonPath("$.instrumentEstimate.quantity").value(60));

        assertThat(jdbc.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single()).isEqualTo(opsBefore);
    }

    @Test
    void blocksCashOnlyUnknownClassAndMissingMarketDataHonestyChecks() throws Exception {
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", account).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40}"))
                .andExpect(status().isOk());

        // 1. Empty account -> empty_portfolio
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("empty_portfolio"));

        // 2. Cash-only -> no_securities with freeCashRub preserved
        ledger.recordDeposit(owner, account, cash("50000", -2));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("no_securities"))
                .andExpect(jsonPath("$.freeCashRub").value(50000));

        // 3. ETF holding -> unknown_asset_class
        long etf = insertSecurity("TMOS", "RU000A101X76", "RUB");
        ledger.recordPurchase(owner, account, new Purchase(etf, bd("10"), bd("6"), "RUB", DAY.minusDays(1),
                cash("-60", -1), Optional.empty()));
        stubShareOrEtfHistory("TMOS", "RU000A101X76", "RUB", "t-invest", "TQTF", "etf", "6.50");
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", account).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("unknown_asset_class"));

        // 4. Separate manual account with market outage -> market_data_unavailable
        UUID outageAccount = ledger.openManualAccount(owner).accountId();
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", outageAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40}"))
                .andExpect(status().isOk());
        long sber = jdbc.sql("INSERT INTO securities (ticker, isin, name, currency) VALUES ('SBER8', 'RU0009029548', 'Sber8', 'RUB') RETURNING id")
                .query(Long.class).single();
        ledger.recordDeposit(owner, outageAccount, cash("10000", -2));
        ledger.recordPurchase(owner, outageAccount, new Purchase(sber, bd("10"), bd("250"), "RUB", DAY.minusDays(1),
                cash("-2500", -1), Optional.empty()));
        when(market.issueHistory("SBER8", "RU0009029548", DAY, DAY)).thenThrow(new MarketDataUnavailableException("down"));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", outageAccount).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("market_data_unavailable"));
    }

    @Test
    void brokerUsesCurrentSnapshotWithoutImportOrLedgerAndRejectsHistoricalDates() throws Exception {
        UUID brokerAccount = UUID.randomUUID();
        UUID brokerLedgerId = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", brokerAccount).param("owner", owner).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", brokerLedgerId).param("account", brokerAccount).update();
        jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, 'fixture', 'SANDBOX')")
                .param("ledger", brokerLedgerId).update();

        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", brokerAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40,\"deviationThresholdPp\":5,\"minAmountRub\":1000}"))
                .andExpect(status().isOk());

        var receivedAt = Instant.now().toString();
        var initial = new com.mikhail.common.broker.BrokerPortfolio(receivedAt,
                List.of(new com.mikhail.common.broker.BrokerPortfolio.Position("fixture-share", "SBER", "share", "100",
                                "300", null, "30000"),
                        new com.mikhail.common.broker.BrokerPortfolio.Position("fixture-bond", "OFZ", "bond", "20",
                                "1000", "12.34", null)),
                "30000", "20000", "0", "75000", "25000", receivedAt, false);
        var changed = new com.mikhail.common.broker.BrokerPortfolio(Instant.now().plusSeconds(1).toString(),
                List.of(new com.mikhail.common.broker.BrokerPortfolio.Position("fixture-share", "SBER", "share", "200",
                                "300", null, "60000"),
                        new com.mikhail.common.broker.BrokerPortfolio.Position("fixture-bond", "OFZ", "bond", "20",
                                "1000", "12.34", null),
                        new com.mikhail.common.broker.BrokerPortfolio.Position("fixture-bond-2", "OFZ2", "bond", "4",
                                "990", "5", null)),
                "60000", "20000", "0", "105000", "25000", receivedAt, false);
        org.mockito.Mockito.when(brokerConnections.currentPortfolio(owner, brokerAccount))
                .thenAnswer(invocation -> {
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return initial;
                }).thenReturn(changed, changed)
                .thenThrow(new IllegalStateException("source unavailable"));

        long operations = jdbc.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single();
        String today = LocalDate.now(com.mikhail.common.marketdata.MarketCalendar.MOSCOW).toString();
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("within_threshold"))
                .andExpect(jsonPath("$.equityValueRub").value(30000))
                .andExpect(jsonPath("$.bondValueRub").value(20000))
                .andExpect(jsonPath("$.freeCashRub").value(25000))
                .andExpect(jsonPath("$.securitiesValueRub").value(50000))
                .andExpect(jsonPath("$.totalAccountValueRub").value(75000))
                .andExpect(jsonPath("$.classes[0].currentSharePercent").value(60))
                .andExpect(jsonPath("$.holdings[1].valueRub").doesNotExist())
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='EQUITY')].amountRub").value(org.hamcrest.Matchers.contains(0.0)))
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='BOND')].amountRub").value(org.hamcrest.Matchers.contains(0.0)))
                .andExpect(jsonPath("$.snapshotAt").value(receivedAt))
                .andExpect(jsonPath("$.holdings[0].sourceInstrumentId").value("fixture-share"));

        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("action_required"))
                .andExpect(jsonPath("$.equityValueRub").value(60000))
                .andExpect(jsonPath("$.bondValueRub").value(20000))
                .andExpect(jsonPath("$.totalAccountValueRub").value(105000))
                .andExpect(jsonPath("$.classes[0].currentSharePercent").value(75))
                .andExpect(jsonPath("$.effectiveBudgetRub").value(25000))
                .andExpect(jsonPath("$.budgetFromFreeCash").value(true))
                .andExpect(jsonPath("$.holdings[1].valueRub").doesNotExist())
                .andExpect(jsonPath("$.holdings[2].valueRub").doesNotExist())
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='EQUITY')].amountRub").value(org.hamcrest.Matchers.contains(3000.0)))
                .andExpect(jsonPath("$.recommendations[?(@.assetClass=='BOND')].amountRub").value(org.hamcrest.Matchers.contains(22000.0)));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser)
                        .param("asOf", today).param("mode", "TRANSFER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("action_required"))
                .andExpect(jsonPath("$.effectiveBudgetRub").value(0))
                .andExpect(jsonPath("$.recommendations[0].action").value("SELL"))
                .andExpect(jsonPath("$.recommendations[0].amountRub").value(12000))
                .andExpect(jsonPath("$.recommendations[1].action").value("BUY"))
                .andExpect(jsonPath("$.recommendations[1].amountRub").value(12000));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("broker_snapshot_unavailable"))
                .andExpect(jsonPath("$.holdings").isEmpty());
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", DAY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("blocked"))
                .andExpect(jsonPath("$.reason").value("current_snapshot_only"));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(otherBrowser).param("asOf", today))
                .andExpect(status().isNotFound());
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single()).isEqualTo(operations);
    }

    @Test
    void brokerKeepsFundOutOfShareBaseAndStillShowsConcreteHoldings() throws Exception {
        UUID brokerAccount = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", brokerAccount).param("owner", owner).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", UUID.randomUUID()).param("account", brokerAccount).update();
        var receivedAt = Instant.now().toString();
        org.mockito.Mockito.when(brokerConnections.currentPortfolio(owner, brokerAccount)).thenReturn(
                new com.mikhail.common.broker.BrokerPortfolio(receivedAt,
                        List.of(new com.mikhail.common.broker.BrokerPortfolio.Position("share", "SBER", "share", "100", "300", null, "30000"),
                                new com.mikhail.common.broker.BrokerPortfolio.Position("bond", "OFZ", "bond", "20", "1000", "12.34", null),
                                new com.mikhail.common.broker.BrokerPortfolio.Position("fund", "TMOS", "etf", "5", "1000", null, "5000")),
                        "30000", "20000", "5000", "80000", "25000", receivedAt, false));
        String today = LocalDate.now(com.mikhail.common.marketdata.MarketCalendar.MOSCOW).toString();
        mvc.perform(put("/api/ledger-accounts/{id}/rebalance/target", brokerAccount).with(browser).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equityPercent\":60,\"bondPercent\":40}"))
                .andExpect(status().isOk());
        // Фонд исключён только из базы долей: 30 000 / 20 000 = 60/40, без блокировки.
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("within_threshold"))
                .andExpect(jsonPath("$.equityValueRub").value(30000))
                .andExpect(jsonPath("$.bondValueRub").value(20000))
                .andExpect(jsonPath("$.fundsValueRub").value(5000))
                .andExpect(jsonPath("$.shareBaseRub").value(50000))
                .andExpect(jsonPath("$.freeCashRub").value(25000))
                .andExpect(jsonPath("$.securitiesValueRub").value(55000))
                .andExpect(jsonPath("$.totalAccountValueRub").value(80000))
                .andExpect(jsonPath("$.classes.length()").value(2))
                .andExpect(jsonPath("$.classes[0].currentSharePercent").value(60.0))
                .andExpect(jsonPath("$.recommendations.length()").value(2))
                .andExpect(jsonPath("$.holdings.length()").value(3))
                .andExpect(jsonPath("$.holdings[2].ticker").value("TMOS"));

        org.mockito.Mockito.when(brokerConnections.currentPortfolio(owner, brokerAccount)).thenReturn(
                new com.mikhail.common.broker.BrokerPortfolio(receivedAt,
                        List.of(new com.mikhail.common.broker.BrokerPortfolio.Position("share", "SBER", "share", "100", null, null, null)),
                        null, null, null, null, "25000", receivedAt, true));
        mvc.perform(get("/api/ledger-accounts/{id}/rebalance", brokerAccount).with(browser).param("asOf", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reason").value("broker_valuation_unavailable"))
                .andExpect(jsonPath("$.holdings[0].valueRub").doesNotExist());
    }

    private long insertSecurity(String ticker, String isin, String currency) {
        return jdbc.sql("INSERT INTO securities (ticker, isin, name, currency) VALUES (:t, :isin, :t, :c) RETURNING id")
                .param("t", ticker).param("isin", isin).param("c", currency).query(Long.class).single();
    }

    private void stubShareHistory(String ticker, String isin, String currency, String source, String board, String close) {
        stubShareOrEtfHistory(ticker, isin, currency, source, board, "share", close);
    }

    private void stubShareOrEtfHistory(String ticker, String isin, String currency, String source, String board, String kind, String close) {
        var identity = new InstrumentIdentity(ticker + "-id", source.equals("t-invest") ? ticker + "-id" : null, null, isin, board, kind);
        var price = new BigDecimal(close);
        when(market.issueHistory(ticker, isin, DAY, DAY)).thenReturn(Optional.of(List.of(
                new MarketDataCandle(DAY, price, price, price, price, 100L, currency, source, identity, null, Instant.now(), price))));
    }

    private void stubBondHistory(String ticker, String isin, String cleanPct, String nominal, String aci) {
        var identity = new InstrumentIdentity(ticker, null, null, isin, "TQOB", "bond");
        var bond = new BondPrice(new BigDecimal(cleanPct), new BigDecimal(nominal), new BigDecimal(aci), DAY);
        when(market.issueHistory(ticker, isin, DAY, DAY)).thenReturn(Optional.of(List.of(
                new MarketDataCandle(DAY, null, null, null, null, 100L, "RUB", "moex-iss", identity, bond,
                        DAY.atTime(18, 0).atZone(com.mikhail.common.marketdata.MarketCalendar.MOSCOW).toInstant(),
                        bond.dirtyPrice()))));
    }

    private static Cash cash(String amount, int dayOffset) {
        return new Cash("RUB", bd(amount), DAY.plusDays(dayOffset));
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }
}
