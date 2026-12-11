package com.mikhail.portfolio;

import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** Opt-in real browser run for E7 /rebalance against bundled SPA and PostgreSQL. */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.address=127.0.0.1",
                "notifications.webhook-url=",
                "app.market-data.base-url=",
                "app.events.enabled=false"
        }
)
class RebalanceBrowserScenario {

    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    @Autowired PasswordEncoder passwords;
    @MockitoBean MarketDataClient market;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
    }

    @Test
    void realRebalanceWorkflowAndResponsiveViewport() throws Exception {
        String email = "e7-browser@fixture.invalid";
        String secret = UUID.randomUUID().toString();
        long owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, :hash) RETURNING id")
                .param("email", email).param("hash", passwords.encode(secret)).query(Long.class).single();

        long sber = jdbc.sql("INSERT INTO securities (ticker, isin, name, currency) VALUES ('SBER', 'RU0009029540', 'Sberbank', 'RUB') RETURNING id")
                .query(Long.class).single();
        long ofz = jdbc.sql("INSERT INTO securities (ticker, isin, name, currency) VALUES ('OFZ', 'RU000A1038V6', 'OFZ 26238', 'RUB') RETURNING id")
                .query(Long.class).single();

        LocalDate evalDay = LocalDate.now(MarketCalendar.MOSCOW).minusDays(3);

        // 1. Multi-asset manual account: 200 SBER * 300 = 60_000 (75%), 20 OFZ * 1000 = 20_000 (25%), free cash = 10_000
        UUID multi = ledger.openManualAccount(owner).accountId();
        ledger.recordDeposit(owner, multi, cash("90000", evalDay.minusDays(5)));
        ledger.recordPurchase(owner, multi, new Purchase(sber, bd("200"), bd("300"), "RUB", evalDay.minusDays(2),
                cash("-60000", evalDay.minusDays(2)), Optional.empty()));
        ledger.recordBondTrade(owner, multi, new BondTrade(true, ofz, bd("20"), new Nominal("RUB", bd("1000")),
                evalDay.minusDays(2), evalDay.minusDays(2), cash("-20000", evalDay.minusDays(2)),
                Optional.empty(), Optional.empty()));

        // 2. Cash-only account: 50_000 RUB, no positions
        UUID cashOnly = ledger.openManualAccount(owner).accountId();
        ledger.recordDeposit(owner, cashOnly, cash("50000", evalDay.minusDays(2)));

        // 3. Broker account with partial reconciliation
        UUID brokerPartial = UUID.randomUUID();
        UUID brokerLedger = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", brokerPartial).param("owner", owner).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", brokerLedger).param("account", brokerPartial).update();
        UUID runId = UUID.randomUUID();
        jdbc.sql("INSERT INTO broker_import_run_identity (run_id, account_id, generation) VALUES (:run, :account, 1)")
                .param("run", runId).param("account", brokerPartial).update();
        jdbc.sql("INSERT INTO broker_import_job (run_id, account_id, source_step, reviewed_through, reviewed_pending, reviewed_conflicts) VALUES (:run, :account, 'COMPLETE', 1, 0, 0)")
                .param("run", runId).param("account", brokerPartial).update();
        jdbc.sql("INSERT INTO broker_import_run (run_id, account_id, generation, status, reason) VALUES (:run, :account, 1, 'partial', 'missing_pages')")
                .param("run", runId).param("account", brokerPartial).update();
        jdbc.sql("INSERT INTO broker_import_reconciliation (run_id, status, reason, compared, mismatches) VALUES (:run, 'partial', 'coverage_unproved', 1, 0)")
                .param("run", runId).update();

        when(market.isConfigured()).thenReturn(true);
        var sberId = new InstrumentIdentity("uid-sber", "uid-sber", null, "RU0009029540", "TQBR", "share");
        when(market.issueHistory("SBER", "RU0009029540", evalDay, evalDay)).thenReturn(Optional.of(List.of(
                new MarketDataCandle(evalDay, bd("300"), bd("300"), bd("300"), bd("300"), 100L,
                        "RUB", "t-invest", sberId, null, Instant.now(), bd("300")))));
        when(market.instrumentInfo("SBER", "RU0009029540"))
                .thenReturn(Optional.of(new InstrumentInfo("SBER", "Sberbank", "RU0009029540", "RUB", 10, "t-invest", sberId)));

        var ofzId = new InstrumentIdentity("OFZ", null, null, "RU000A1038V6", "TQOB", "bond");
        var ofzBond = new BondPrice(bd("98"), bd("1000"), bd("20"), evalDay);
        when(market.issueHistory("OFZ", "RU000A1038V6", evalDay, evalDay)).thenReturn(Optional.of(List.of(
                new MarketDataCandle(evalDay, null, null, null, null, 100L,
                        "RUB", "moex-iss", ofzId, ofzBond,
                        evalDay.atTime(18, 0).atZone(MarketCalendar.MOSCOW).toInstant(), ofzBond.dirtyPrice()))));
        when(market.instrumentInfo("OFZ", "RU000A1038V6"))
                .thenReturn(Optional.of(new InstrumentInfo("OFZ", "OFZ 26238", "RU000A1038V6", "RUB", 1, "moex-iss", ofzId)));

        Path frontend = Path.of("../frontend").toRealPath();
        String pythonCmd = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                && java.nio.file.Files.isExecutable(Path.of("C:\\Python314\\python.exe"))
                ? "C:\\Python314\\python.exe" : "python3";

        ProcessBuilder command = new ProcessBuilder(
                pythonCmd, "-u", frontend.resolve("tests/e7_browser.py").toString(),
                frontend.resolve("dist").toString(),
                Integer.toString(port),
                multi.toString(),
                cashOnly.toString(),
                brokerPartial.toString(),
                evalDay.toString());
        command.environment().put("NO_PROXY", "127.0.0.1,localhost");
        command.environment().put("no_proxy", "127.0.0.1,localhost");
        command.environment().put("E7_FIXTURE_EMAIL", email);
        command.environment().put("E7_FIXTURE_PASSWORD", secret);
        command.redirectErrorStream(true);

        Path logFile = java.nio.file.Files.createTempFile("e7-browser-", ".log");
        command.redirectOutput(logFile.toFile());
        Process process = command.start();
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        String output = java.nio.file.Files.exists(logFile)
                ? java.nio.file.Files.readString(logFile, StandardCharsets.UTF_8) : "";
        java.nio.file.Files.deleteIfExists(logFile);
        System.out.println(output);
        if (!finished) {
            throw new AssertionError("E7 browser run timed out. Output:\n" + output);
        }
        assertThat(process.exitValue()).isZero();
        assertThat(output).contains("E7_BROWSER_OK");
    }

    private static BigDecimal bd(String n) {
        return new BigDecimal(n);
    }

    private static Cash cash(String n, LocalDate day) {
        return new Cash("RUB", bd(n), day);
    }
}
