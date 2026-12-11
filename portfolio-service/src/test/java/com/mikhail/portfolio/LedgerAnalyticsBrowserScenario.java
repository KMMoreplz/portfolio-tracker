package com.mikhail.portfolio;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in real browser run on the bundled SPA and disposable Testcontainers database. */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "notifications.webhook-url=", "app.market-data.base-url=", "app.events.enabled=false"})
class LedgerAnalyticsBrowserScenario {
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    @Autowired PasswordEncoder passwords;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",db::getJdbcUrl);
        registry.add("spring.datasource.username",db::getUsername);
        registry.add("spring.datasource.password",db::getPassword);
    }

    @Test
    void realDashboardAndCalendar() throws Exception {
        String email = "e6-browser@fixture.invalid";
        String secret = UUID.randomUUID().toString();
        long owner = jdbc.sql("INSERT INTO users (email,password_hash) VALUES (:email,:hash) RETURNING id")
                .param("email",email).param("hash",passwords.encode(secret)).query(Long.class).single();
        long instrument = jdbc.sql("INSERT INTO securities (ticker,name,currency) VALUES ('E6FIX','E6 fixture','RUB') RETURNING id")
                .query(Long.class).single();
        var date = LocalDate.now(MarketCalendar.MOSCOW).minusDays(18);
        var closed = ledger.openManualAccount(owner).accountId();
        ledger.recordDeposit(owner,closed,cash("500",date));
        ledger.recordPurchase(owner,closed,new Purchase(instrument,bd("10"),bd("20"),"RUB",date.plusDays(2),
                cash("-202",date.plusDays(2)),Optional.of(new Fee(cash("-2",date.plusDays(2)),FeeTreatment.INCLUDED_IN_CASH))));
        ledger.recordSale(owner,closed,new Sale(instrument,bd("10"),bd("21"),"RUB",date.plusDays(8),
                cash("209",date.plusDays(8)),Optional.of(new Fee(cash("-1",date.plusDays(8)),FeeTreatment.INCLUDED_IN_CASH))));
        ledger.recordDividend(owner,closed,cash("13.000000001",date.plusDays(9)));
        var partial = ledger.openManualAccount(owner).accountId();
        ledger.recordOpeningPosition(owner,partial,instrument,new OpeningPosition(UUID.randomUUID(),date,bd("2"),"synthetic snapshot",
                null,false,null));
        var frontend = Path.of("../frontend").toRealPath();
        var pythonCmd = System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("win")
                && java.nio.file.Files.isExecutable(Path.of("C:\\Python314\\python.exe"))
                ? "C:\\Python314\\python.exe" : "python3";
        var command = new ProcessBuilder(pythonCmd,"-u",frontend.resolve("tests/e6_browser.py").toString(),
                frontend.resolve("dist").toString(),Integer.toString(port),closed.toString(),partial.toString());
        command.environment().put("NO_PROXY","127.0.0.1,localhost");
        command.environment().put("no_proxy","127.0.0.1,localhost");
        command.environment().put("E6_FIXTURE_EMAIL",email);
        command.environment().put("E6_FIXTURE_PASSWORD",secret);
        command.redirectErrorStream(true);
        var logFile = java.nio.file.Files.createTempFile("e6-browser-",".log");
        command.redirectOutput(logFile.toFile());
        var process = command.start();
        boolean finished = process.waitFor(90,TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        var output = java.nio.file.Files.exists(logFile) ? java.nio.file.Files.readString(logFile,StandardCharsets.UTF_8) : "";
        java.nio.file.Files.deleteIfExists(logFile);
        System.out.println(output);
        if (!finished) {
            throw new AssertionError("E6 browser run timed out. Output:\n" + output);
        }
        assertThat(process.exitValue()).isZero();
        assertThat(output).contains("E6_BROWSER_OK");
    }

    private static BigDecimal bd(String n) { return new BigDecimal(n); }
    private static Cash cash(String n,LocalDate day) { return new Cash("RUB",bd(n),day); }
}
