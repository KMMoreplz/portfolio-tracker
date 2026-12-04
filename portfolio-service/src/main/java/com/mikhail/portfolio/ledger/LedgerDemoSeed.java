package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Input;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Scope;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Evidence;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Synthetic-only seed. No import and no writes to legacy portfolio/position/transactions. */
@Component
@Profile("ledger-demo")
public class LedgerDemoSeed implements ApplicationRunner {
    public static final String TICKER = "DEMO-E26";
    public static final LocalDate AS_OF = LocalDate.of(2026, 11, 24);
    private static final String OWNER = "owner@ledger-demo.invalid";
    private static final String OTHER = "other@ledger-demo.invalid";
    private static final String PASSWORD = "ledger-demo-only";
    private static final LocalDate BUY_DAY = AS_OF.minusDays(4);
    private static final LocalDate SELL_DAY = AS_OF.minusDays(2);
    private final JdbcClient jdbc;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final ManualLedgerService manual;
    private final BrokerLedgerObservationStore observations;
    private final BrokerLedgerService broker;

    public LedgerDemoSeed(JdbcClient jdbc, UserRepository users, PasswordEncoder passwords, ManualLedgerService manual,
                          BrokerLedgerObservationStore observations, BrokerLedgerService broker) {
        this.jdbc = jdbc;
        this.users = users;
        this.passwords = passwords;
        this.manual = manual;
        this.observations = observations;
        this.broker = broker;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        // Serialize read + seed; the owner marker and all facts commit (or roll back) together.
        jdbc.sql("SELECT pg_advisory_xact_lock(2606, 1)").query((row, i) -> true).single();
        if (users.existsByEmail(OWNER)) return;
        long owner = users.insert(OWNER, passwords.encode(PASSWORD)).getId();
        users.insert(OTHER, passwords.encode(PASSWORD));
        long instrument = jdbc.sql("""
                INSERT INTO securities(ticker, name, currency) VALUES (:ticker, 'Демонстрационная бумага', 'RUB') RETURNING id
                """).param("ticker", TICKER).query(Long.class).single();

        var account = manual.openManualAccount(owner).accountId();
        manual.recordDeposit(owner, account, cash("100", BUY_DAY.minusDays(1)));
        manual.recordPurchase(owner, account, new Purchase(instrument, new BigDecimal("3"), new BigDecimal("10"),
                "RUB", BUY_DAY, cash("-30", BUY_DAY), Optional.of(fee("-1", BUY_DAY))));
        manual.recordSale(owner, account, new Sale(instrument, new BigDecimal("3"), new BigDecimal("15"),
                "RUB", SELL_DAY, cash("45", SELL_DAY), Optional.of(fee("-2", SELL_DAY))));

        var scope = new Scope("ledger-demo", BrokerLedgerObservationStore.Environment.SANDBOX, "synthetic-account");
        var brokerAccount = seedBrokerAccount(owner, scope);
        var observation = observations.append(owner, brokerAccount, scope,
                new Input("fixture", "e26-compiled-fixture", "UNKNOWN_ACTION", null, "text/plain",
                        "synthetic unsupported instrument action".getBytes(StandardCharsets.UTF_8), Optional.empty(), Set.of()));
        broker.reviewUnresolved(owner, brokerAccount, new Evidence(UUID.randomUUID(), observation,
                        "Синтетическое действие по бумаге не поддерживается", List.of()),
                BrokerLedgerService.Status.UNSUPPORTED, null, instrument, SELL_DAY, List.of());
    }

    private UUID seedBrokerAccount(long owner, Scope scope) {
        var account = UUID.randomUUID();
        var ledger = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", account).param("owner", owner).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:ledger, :account)")
                .param("ledger", ledger).param("account", account).update();
        jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, :broker, :environment)")
                .param("ledger", ledger).param("broker", scope.broker()).param("environment", scope.environment().name()).update();
        jdbc.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:ledger, :ref)")
                .param("ledger", ledger).param("ref", scope.externalAccountRef()).update();
        return account;
    }

    private static Cash cash(String amount, LocalDate day) {
        return new Cash("RUB", new BigDecimal(amount), day);
    }

    private static Fee fee(String amount, LocalDate day) {
        return new Fee(cash(amount, day), ManualLedgerService.FeeTreatment.SEPARATE);
    }
}
