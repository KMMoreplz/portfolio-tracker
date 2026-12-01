package com.mikhail.portfolio;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@Testcontainers
class LedgerFoundationIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final String[] LEDGER_TABLES = {
            "ledger_account", "account_ledger", "ledger_operation",
            "ledger_cash_movement", "ledger_instrument_movement", "ledger_fee"
    };
    private static JdbcClient database;
    private static TransactionTemplate transaction;

    @BeforeAll
    static void migrate() {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        database = JdbcClient.create(source);
        transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        database.sql("CREATE ROLE portfolio_runtime").update();
        database.sql("CREATE ROLE market_runtime").update();
        Flyway.configure().dataSource(source).defaultSchema("public")
                .locations("classpath:db/migration", "classpath:db/roles").load().migrate();
    }

    @Test
    void createsEmptyLedgerTablesWithoutBackfill() {
        var tables = database.sql("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name IN (
                    'ledger_account', 'account_ledger', 'ledger_operation',
                    'ledger_cash_movement', 'ledger_instrument_movement', 'ledger_fee')
                """).query(String.class).list();
        assertThat(tables).as("ledger schema is created by Flyway")
                .containsExactlyInAnyOrder(LEDGER_TABLES);
        for (String table : LEDGER_TABLES) {
            assertThat(database.sql("SELECT count(*) FROM " + table).query(Long.class).single())
                    .as("clean start in %s", table).isZero();
        }
    }

    @Test
    void rolesPermitPortfolioAppendButNotMarketReadOrRuntimeRewrite() {
        for (String table : LEDGER_TABLES) {
            assertThat(database.sql("""
                    SELECT privilege_type FROM information_schema.role_table_grants
                    WHERE table_schema = 'public' AND table_name = :table AND grantee = 'portfolio_runtime'
                    """).param("table", table).query(String.class).list())
                    .as("dedicated append-only rights on %s", table).containsExactlyInAnyOrder("SELECT", "INSERT");
            assertThat(database.sql("""
                    SELECT has_table_privilege('market_runtime', :table, 'SELECT,INSERT,UPDATE,DELETE')
                    """).param("table", "public." + table).query(Boolean.class).single())
                    .as("market has no journal rights on %s", table).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DIVIDEND", "WITHDRAWAL"})
    void runtimeCanAppendCashOperationKinds(String kind) {
        transaction.executeWithoutResult(status -> {
            long owner = database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                    .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
            UUID account = UUID.randomUUID();
            UUID ledger = UUID.randomUUID();
            database.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'MANUAL')")
                    .param("id", account).param("owner", owner).update();
            database.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                    .param("id", ledger).param("account", account).update();
            database.sql("SET LOCAL ROLE portfolio_runtime").update();
            UUID operation = UUID.randomUUID();
            org.assertj.core.api.Assertions.assertThatCode(() -> database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:op, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                    """).param("op", operation).param("ledger", ledger).param("kind", kind).param("owner", owner).update())
                    .as("runtime can append cash-only operation %s", kind).doesNotThrowAnyException();
            assertThat(database.sql("SELECT kind FROM ledger_operation WHERE id = :op")
                    .param("op", operation).query(String.class).single()).isEqualTo(kind);
            var amount = new java.math.BigDecimal("DIVIDEND".equals(kind) ? "40" : "-40");
            assertThat(database.sql("""
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    VALUES (:op, 'RUB', :amount, DATE '2026-01-03')
                    """).param("op", operation).param("amount", amount).update()).isOne();
            assertThat(database.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :op")
                    .param("op", operation).query(java.math.BigDecimal.class).single()).isEqualByComparingTo(amount);
            status.setRollbackOnly();
        });
    }

    @Test
    void runtimeCanAdvanceTradeGuardWithoutRewritingTheJournal() {
        assertThat(database.sql("SELECT to_regclass('public.ledger_trade_write_guard')::text")
                .query(String.class).optional()).as("Flyway creates the separate write guard").isPresent();
        transaction.executeWithoutResult(status -> {
            long owner = database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                    .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
            UUID account = UUID.randomUUID();
            UUID ledger = UUID.randomUUID();
            database.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'MANUAL')")
                    .param("id", account).param("owner", owner).update();
            database.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                    .param("id", ledger).param("account", account).update();
            database.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertThat(database.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
            for (boolean marker : new boolean[]{false, true}) {
                assertThat(database.sql("""
                        INSERT INTO ledger_trade_write_guard (ledger_id) VALUES (:ledger)
                        ON CONFLICT (ledger_id) DO UPDATE
                        SET write_marker = NOT ledger_trade_write_guard.write_marker
                        """).param("ledger", ledger).update()).isOne();
                assertThat(database.sql("SELECT write_marker FROM ledger_trade_write_guard WHERE ledger_id = :ledger")
                        .param("ledger", ledger).query(Boolean.class).single()).isEqualTo(marker);
            }
            assertThat(database.sql("""
                    SELECT has_table_privilege('portfolio_runtime', 'ledger_operation', 'UPDATE')
                        OR has_table_privilege('portfolio_runtime', 'ledger_trade_write_guard', 'DELETE')
                        OR has_column_privilege('portfolio_runtime', 'ledger_trade_write_guard', 'ledger_id', 'UPDATE')
                        OR has_any_column_privilege('market_runtime', 'ledger_trade_write_guard', 'SELECT,INSERT,UPDATE')
                        OR has_table_privilege('market_runtime', 'ledger_trade_write_guard', 'DELETE')
                    """).query(Boolean.class).single()).isFalse();
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"infinity", "-infinity"})
    void databaseRejectsInfiniteCashTradeAndFeeDates(String value) {
        assertSoftly(softly -> {
            for (String statement : new String[]{
                    """
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    VALUES (:operation, 'RUB', -100, CAST(:day AS DATE))
                    """,
                    """
                    INSERT INTO ledger_instrument_movement
                        (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                    VALUES (:operation, :instrument, 2, 50, 'RUB', CAST(:day AS DATE))
                    """,
                    """
                    INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                    VALUES (:operation, 'RUB', -1, CAST(:day AS DATE), 'SEPARATE')
                    """
            }) {
                softly.assertThatThrownBy(() -> tryInsertMovement(statement, value)).as(statement.lines().findFirst().orElseThrow())
                        .isInstanceOfSatisfying(DataIntegrityViolationException.class, error -> {
                            assertThat(error.getRootCause()).isInstanceOfSatisfying(SQLException.class,
                                    sql -> assertThat(sql.getSQLState()).isEqualTo("23514"));
                        });
            }
        });
    }

    private void tryInsertMovement(String statement, String date) {
        transaction.executeWithoutResult(status -> {
            long owner = database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                    .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
            long instrument = database.sql("""
                    INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'Fixture instrument', 'RUB') RETURNING id
                    """).param("ticker", "L" + owner).query(Long.class).single();
            UUID account = UUID.randomUUID();
            UUID ledger = UUID.randomUUID();
            UUID operation = UUID.randomUUID();
            database.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:account, :owner, 'MANUAL')")
                    .param("account", account).param("owner", owner).update();
            database.sql("INSERT INTO account_ledger (id, account_id) VALUES (:ledger, :account)")
                    .param("ledger", ledger).param("account", account).update();
            database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:operation, :ledger, 'BUY', 'MANUAL', 'CONFIRMED', :owner)
                    """).param("operation", operation).param("ledger", ledger).param("owner", owner).update();
            database.sql(statement).param("operation", operation).param("instrument", instrument).param("day", date).update();
            status.setRollbackOnly();
        });
    }
}
