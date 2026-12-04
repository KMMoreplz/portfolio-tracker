package com.mikhail.portfolio;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@Testcontainers
class LedgerFoundationIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final String[] LEDGER_TABLES = {
            "ledger_account", "account_ledger", "ledger_operation",
            "ledger_cash_movement", "ledger_instrument_movement", "ledger_fee", "ledger_dividend_tax",
            "ledger_fx_exchange", "ledger_bond_event", "ledger_bond_accrued_interest", "ledger_bond_principal_cash",
            "ledger_position_opening", "ledger_position_adjustment", "ledger_position_adjustment_cancellation"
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
                    'ledger_cash_movement', 'ledger_instrument_movement', 'ledger_fee', 'ledger_dividend_tax',
                    'ledger_fx_exchange', 'ledger_bond_event', 'ledger_bond_accrued_interest', 'ledger_bond_principal_cash',
                    'ledger_position_opening', 'ledger_position_adjustment', 'ledger_position_adjustment_cancellation')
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
    @ValueSource(strings = {"DIVIDEND", "WITHDRAWAL", "COUPON", "ACCOUNT_FEE", "TAX_PAYMENT", "TAX_REFUND", "BOND_PRINCIPAL_CREDIT"})
    void runtimeCanAppendCashOperationKinds(String kind) {
        var amount = new BigDecimal(switch (kind) {
            case "DIVIDEND", "COUPON", "TAX_REFUND", "BOND_PRINCIPAL_CREDIT" -> "40";
            default -> "-40";
        });
        appendCashAsRuntime(kind, amount);
        assertThatThrownBy(() -> appendCashAsRuntime(kind, amount.negate()))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class,
                        failure -> assertThat(failure.getMostSpecificCause())
                                .isInstanceOfSatisfying(PSQLException.class, sql -> {
                                    assertThat(sql.getSQLState()).isEqualTo("23514");
                                    assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_cash_movement_kind_direction");
                                }));
    }

    private void appendCashAsRuntime(String kind, BigDecimal amount) {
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

            assertThat(database.sql("""
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    VALUES (:op, 'RUB', :amount, DATE '2026-01-03')
                    """).param("op", operation).param("amount", amount).update()).isOne();
            assertThat(database.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :op")
                    .param("op", operation).query(BigDecimal.class).single()).isEqualByComparingTo(amount);
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"DIVIDEND", "DEPOSIT", "FOREIGN_INCLUDED", "MISSING_CASH"})
    void runtimeCanAppendTaxOnlyForACompatibleDividendCredit(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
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
            UUID operation = UUID.randomUUID();
            database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:op, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                    """).param("op", operation).param("ledger", ledger)
                    .param("kind", "DEPOSIT".equals(scenario) ? "DEPOSIT" : "DIVIDEND").param("owner", owner).update();
            if (!"MISSING_CASH".equals(scenario)) {
                database.sql("""
                        INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                        VALUES (:op, 'RUB', 87, DATE '2026-01-03')
                        """).param("op", operation).update();
            }
            assertThat(database.sql("""
                    INSERT INTO ledger_dividend_tax (operation_id, currency, amount, cash_date, treatment)
                    VALUES (:op, :currency, -13, DATE '2026-01-02', 'INCLUDED_IN_CASH')
                    """).param("op", operation).param("currency", "FOREIGN_INCLUDED".equals(scenario) ? "USD" : "RUB")
                    .update()).isOne();
            assertThat(database.sql("SELECT amount FROM ledger_dividend_tax WHERE operation_id = :op")
                    .param("op", operation).query(BigDecimal.class).single()).isEqualByComparingTo("-13");
            status.setRollbackOnly();
        });
        if ("DIVIDEND".equals(scenario)) {
            attempt.run();
        } else {
            String expectedState = "MISSING_CASH".equals(scenario) ? "23503" : "23514";
            String expectedConstraint = switch (scenario) {
                case "DEPOSIT" -> "ledger_dividend_tax_parent_kind";
                case "FOREIGN_INCLUDED" -> "ledger_dividend_tax_included_currency";
                default -> "ledger_dividend_tax_operation_id_fkey";
            };
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                    failure -> assertThat(failure.getMostSpecificCause())
                            .isInstanceOfSatisfying(PSQLException.class, sql -> {
                                assertThat(sql.getSQLState()).isEqualTo(expectedState);
                                assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo(expectedConstraint);
                            }));
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_dividend_tax").query(Long.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"OK", "SAME_CURRENCY", "OTHER_KIND", "SINGLE_CASH", "UNLINKED_FEE", "INVALID_INCLUDED_FEE"})
    void runtimeCannotMisclassifyOrDoubleBookFxLegs(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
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
            UUID operation = UUID.randomUUID();
            database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:op, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                    """).param("op", operation).param("ledger", ledger)
                    .param("kind", "OTHER_KIND".equals(scenario) ? "DIVIDEND" : "FX_EXCHANGE").param("owner", owner).update();
            if (!"UNLINKED_FEE".equals(scenario)) {
                assertThat(database.sql("""
                        INSERT INTO ledger_fx_exchange (operation_id, debit_currency, debit_amount, debit_date,
                                                        credit_currency, credit_amount, credit_date)
                        VALUES (:op, 'RUB', -100, DATE '2026-01-03', :credit, 1, DATE '2026-01-04')
                        """).param("op", operation).param("credit", "SAME_CURRENCY".equals(scenario) ? "RUB" : "USD")
                        .update()).isOne();
            }
            if ("SINGLE_CASH".equals(scenario)) {
                database.sql("""
                        INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                        VALUES (:op, 'RUB', -100, DATE '2026-01-03')
                        """).param("op", operation).update();
            } else {
                assertThat(database.sql("""
                        INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                        VALUES (:op, :currency, -0.01, DATE '2026-01-03', 'INCLUDED_IN_CASH')
                        """).param("op", operation).param("currency", "INVALID_INCLUDED_FEE".equals(scenario) ? "EUR" : "RUB")
                        .update()).isOne();
            }
            status.setRollbackOnly();
        });
        if ("OK".equals(scenario)) {
            attempt.run();
        } else {
            String constraint = switch (scenario) {
                case "SAME_CURRENCY" -> "ledger_fx_distinct_currencies";
                case "OTHER_KIND" -> "ledger_fx_exchange_kind";
                case "SINGLE_CASH" -> "ledger_fx_exchange_uses_two_legs";
                default -> "ledger_fx_fee_requires_exchange";
            };
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                    failure -> assertThat(failure.getMostSpecificCause())
                            .isInstanceOfSatisfying(PSQLException.class, sql -> {
                                assertThat(sql.getSQLState()).isEqualTo("23514");
                                assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
                            }));
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_fx_exchange").query(Long.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MATCH", "OTHER_ACCOUNT", "OTHER_KIND", "DIRECT_MOVEMENT", "AMORTIZATION_DELIVERY"})
    void runtimeCannotTurnAmortizationIntoDeliveryOrDuplicateCash(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            long owner = database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                    .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
            String ticker = "B" + owner;
            long instrument = database.sql("INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'Fixture', 'RUB') RETURNING id")
                    .param("ticker", ticker).query(Long.class).single();
            UUID ledger = newBondFixtureLedger(owner);
            UUID receiptLedger = "OTHER_ACCOUNT".equals(scenario) ? newBondFixtureLedger(owner) : ledger;
            database.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertThat(database.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
            UUID effect = insertBondFixtureOperation(owner, ledger, "BOND_EVENT");
            assertThat(database.sql("""
                    INSERT INTO ledger_bond_event (operation_id, instrument_id, event_kind, effective_date,
                                                    quantity_delta, nominal_currency, nominal_before, nominal_after)
                    VALUES (:op, :instrument, 'AMORTIZATION', DATE '2026-03-02', :quantity, 'RUB', 1000, 666.67)
                    """).param("op", effect).param("instrument", instrument)
                    .param("quantity", "AMORTIZATION_DELIVERY".equals(scenario) ? -1 : 0).update()).isOne();
            UUID receipt = "DIRECT_MOVEMENT".equals(scenario) ? effect : insertBondFixtureOperation(owner, receiptLedger,
                    "OTHER_KIND".equals(scenario) ? "DEPOSIT" : "BOND_PRINCIPAL_CREDIT");
            assertThat(database.sql("""
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    VALUES (:op, 'RUB', 950, DATE '2026-03-03')
                    """).param("op", receipt).update()).isOne();
            assertThat(database.sql("""
                    INSERT INTO ledger_bond_principal_cash (effect_id, cash_operation_id, recorded_by)
                    VALUES (:effect, :receipt, :owner)
                    """).param("effect", effect).param("receipt", receipt).param("owner", owner).update()).isOne();
            assertThat(database.sql("SELECT cash_operation_id FROM ledger_bond_principal_cash WHERE effect_id = :effect")
                    .param("effect", effect).query(UUID.class).single()).isEqualTo(receipt);
            status.setRollbackOnly();
        });
        if ("MATCH".equals(scenario)) {
            attempt.run();
        } else {
            String constraint = switch (scenario) {
                case "DIRECT_MOVEMENT" -> "ledger_bond_trade_cash_kind";
                case "AMORTIZATION_DELIVERY" -> "ledger_bond_event_shape";
                default -> "ledger_bond_principal_cash_matches_effect";
            };
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                    failure -> assertThat(failure.getMostSpecificCause())
                            .isInstanceOfSatisfying(PSQLException.class, sql -> {
                                assertThat(sql.getSQLState()).isEqualTo("23514");
                                assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
                            }));
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_bond_principal_cash").query(Long.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEPOSIT", "BUY", "SELL"})
    void runtimeRejectsWrongCashDirectionWithoutAnyFee(String kind) {
        assertTradeConstraint(() -> transaction.executeWithoutResult(status -> {
            long owner = newFixtureOwner();
            var journal = newBondFixtureLedger(owner);
            becomePortfolioRuntime();
            var op = insertBondFixtureOperation(owner, journal, kind);
            insertTradeCashFixture(op, kind.equals("BUY") ? "100" : "-100");
            status.setRollbackOnly();
        }), "ledger_cash_movement_kind_direction");
    }

    @ParameterizedTest
    @ValueSource(strings = {"BUY", "SELL", "DEPOSIT"})
    void runtimeRejectsContradictoryOrNonTradeInstrumentMovement(String kind) {
        assertTradeConstraint(() -> transaction.executeWithoutResult(status -> {
            long owner = newFixtureOwner();
            long instrument = newFixtureInstrument(owner);
            var journal = newBondFixtureLedger(owner);
            becomePortfolioRuntime();
            var op = insertBondFixtureOperation(owner, journal, kind);
            database.sql("""
                    INSERT INTO ledger_instrument_movement
                        (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                    VALUES (:op, :instrument, :quantity, 100, 'RUB', DATE '2026-03-01')
                    """).param("op", op).param("instrument", instrument)
                    .param("quantity", kind.equals("BUY") ? -1 : 1).update();
            status.setRollbackOnly();
        }), "ledger_instrument_movement_matches_trade");
    }

    @Test
    void runtimeRejectsDifferentOperationRecorderAndJournalOwner() {
        assertTradeConstraint(() -> transaction.executeWithoutResult(status -> {
            long owner = newFixtureOwner();
            long foreign = newFixtureOwner();
            var journal = newBondFixtureLedger(owner);
            becomePortfolioRuntime();
            insertBondFixtureOperation(foreign, journal, "DEPOSIT");
            status.setRollbackOnly();
        }), "ledger_operation_matches_owner");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMPTY", "NEGATIVE", "EMPTY_WITH_COST"})
    void positionOpeningAcceptsOnlyAnUnvaluedExplicitZero(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long owner = newFixtureOwner();
            long instrument = newFixtureInstrument(owner);
            UUID journal = newBondFixtureLedger(owner);
            UUID id = UUID.randomUUID();
            becomePortfolioRuntime();
            database.sql("""
                    INSERT INTO ledger_position_opening (id, ledger_id, instrument_id, as_of, quantity, provenance,
                        bond, recorded_by, cost_currency, cost_amount)
                    VALUES (:id, :journal, :instrument, DATE '2026-03-10', :quantity, 'dated statement', false, :owner,
                        :currency, :cost)
                    """).param("id", id).param("journal", journal).param("instrument", instrument)
                    .param("quantity", scenario.equals("NEGATIVE") ? -1 : 0).param("owner", owner)
                    .param("currency", scenario.equals("EMPTY_WITH_COST") ? "RUB" : null)
                    .param("cost", scenario.equals("EMPTY_WITH_COST") ? BigDecimal.ONE : null).update();
            assertThat(database.sql("SELECT quantity FROM ledger_position_opening WHERE id = :id")
                    .param("id", id).query(BigDecimal.class).single()).isZero();
        });
        switch (scenario) {
            case "EMPTY" -> org.junit.jupiter.api.Assertions.assertDoesNotThrow(attempt::run);
            case "NEGATIVE" -> assertTradeConstraint(attempt, "ledger_position_opening_quantity_check");
            case "EMPTY_WITH_COST" -> assertTradeConstraint(attempt, "ledger_position_empty_opening_no_basis");
            default -> throw new AssertionError(scenario);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MATCH", "FOREIGN_OWNER", "STALE_BASIS", "OTHER_JOURNAL", "SECOND_ADJUSTMENT", "FOREIGN_CANCEL", "OVERLAP_TRADE"})
    void positionFactsAreScopedAndAppendOnlyAtRuntime(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            // Even the unexpected-success branch must roll back this synthetic fixture.
            status.setRollbackOnly();
            long owner = newFixtureOwner();
            long otherOwner = newFixtureOwner();
            long instrument = newFixtureInstrument(owner);
            UUID journal = newBondFixtureLedger(owner);
            UUID otherJournal = newBondFixtureLedger(owner);
            UUID opening = UUID.randomUUID();
            UUID adjustment = UUID.randomUUID();
            becomePortfolioRuntime();
            database.sql("""
                    INSERT INTO ledger_position_opening (id, ledger_id, instrument_id, as_of, quantity, provenance, bond, recorded_by)
                    VALUES (:id, :ledger, :instrument, DATE '2026-03-10', 4, 'statement', false, :author)
                    """).param("id", opening).param("ledger", journal).param("instrument", instrument)
                    .param("author", scenario.equals("FOREIGN_OWNER") ? otherOwner : owner).update();
            if (scenario.equals("OVERLAP_TRADE")) {
                var trade = insertBondFixtureOperation(owner, journal, "BUY");
                database.sql("""
                        INSERT INTO ledger_instrument_movement (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                        VALUES (:operation, :instrument, 1, 10, 'RUB', DATE '2026-03-10')
                        """).param("operation", trade).param("instrument", instrument).update();
                return;
            }
            insertOpeningAdjustment(adjustment, scenario.equals("OTHER_JOURNAL") ? otherJournal : journal, instrument,
                    opening, owner, scenario.equals("STALE_BASIS") ? 3 : 4);
            if (scenario.equals("SECOND_ADJUSTMENT")) {
                insertOpeningAdjustment(UUID.randomUUID(), journal, instrument, opening, owner, 4);
                return;
            }
            assertThat(database.sql("SELECT replacement_quantity FROM ledger_active_position_adjustment WHERE id = :id")
                    .param("id", adjustment).query(BigDecimal.class).single()).isEqualByComparingTo("5");
            database.sql("""
                    INSERT INTO ledger_position_adjustment_cancellation (id, adjustment_id, reason, recorded_by)
                    VALUES (:id, :adjustment, 'withdrawn', :owner)
                    """).param("id", UUID.randomUUID()).param("adjustment", adjustment)
                    .param("owner", scenario.equals("FOREIGN_CANCEL") ? otherOwner : owner).update();
            assertThat(database.sql("SELECT count(*) FROM ledger_active_position_adjustment WHERE id = :id")
                    .param("id", adjustment).query(Long.class).single()).isZero();
            assertThat(database.sql("SELECT quantity FROM ledger_position_opening WHERE id = :id")
                    .param("id", opening).query(BigDecimal.class).single()).isEqualByComparingTo("4");
        });
        switch (scenario) {
            case "MATCH" -> attempt.run();
            case "FOREIGN_OWNER" -> assertTradeConstraint(attempt, "ledger_position_opening_matches_owner");
            case "STALE_BASIS", "OTHER_JOURNAL" -> assertTradeConstraint(attempt, "ledger_position_adjustment_matches_fact");
            case "SECOND_ADJUSTMENT" -> assertTradeConstraint(attempt, "ledger_position_adjustment_one_active");
            case "FOREIGN_CANCEL" -> assertTradeConstraint(attempt, "ledger_position_cancellation_matches_author");
            case "OVERLAP_TRADE" -> assertTradeConstraint(attempt, "ledger_trade_after_compatible_opening");
            default -> throw new AssertionError(scenario);
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_position_opening").query(Long.class).single()).isZero();
        assertThat(database.sql("SELECT count(*) FROM ledger_position_adjustment").query(Long.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MATCH", "FOREIGN_AUTHOR", "UPDATE", "DELETE"})
    void runtimeCanApplyManualRevisionButCannotRewriteItsAudit(String scenario) {
        var revision = UUID.randomUUID();
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long owner = newFixtureOwner();
            long foreign = newFixtureOwner();
            long instrument = newFixtureInstrument(owner);
            var journal = newBondFixtureLedger(owner);
            becomePortfolioRuntime();
            var trade = insertBondFixtureOperation(owner, journal, "BUY");
            insertTradeCashFixture(trade, "-100");
            database.sql("""
                    INSERT INTO ledger_instrument_movement (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                    VALUES (:op, :instrument, 1, 100, 'RUB', DATE '2026-03-01')
                    """).param("op", trade).param("instrument", instrument).update();
            database.sql("""
                    INSERT INTO ledger_manual_operation_revision (id, ledger_id, root_id, previous_id, reason, recorded_by)
                    VALUES (:id, :journal, :trade, :trade, 'owner cancels the journal fact', :owner)
                    """).param("id", revision).param("journal", journal).param("trade", trade)
                    .param("owner", scenario.equals("FOREIGN_AUTHOR") ? foreign : owner).update();
            database.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            assertThat(database.sql("SELECT count(*) FROM ledger_replay_monetary_component WHERE operation_id = :op")
                    .param("op", trade).query(Long.class).single()).isZero();
            assertThat(database.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :op")
                    .param("op", trade).query(BigDecimal.class).single()).isEqualByComparingTo("-100");
            assertThat(database.sql("SELECT previous_id FROM ledger_manual_operation_revision WHERE id = :id")
                    .param("id", revision).query(UUID.class).single()).isEqualTo(trade);
            if (scenario.equals("UPDATE")) database.sql("UPDATE ledger_manual_operation_revision SET reason = 'rewrite' WHERE id = :id")
                    .param("id", revision).update();
            if (scenario.equals("DELETE")) database.sql("DELETE FROM ledger_manual_operation_revision WHERE id = :id")
                    .param("id", revision).update();
        });
        switch (scenario) {
            case "MATCH" -> attempt.run();
            case "FOREIGN_AUTHOR" -> assertTradeConstraint(attempt, "ledger_manual_revision_matches_trade");
            default -> assertThatThrownBy(attempt::run).hasRootCauseInstanceOf(PSQLException.class)
                    .satisfies(e -> assertThat(((PSQLException) e.getCause()).getSQLState()).isEqualTo("42501"));
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_manual_operation_revision WHERE id = :id")
                .param("id", revision).query(Long.class).single()).isZero();
    }

    private void insertOpeningAdjustment(UUID id, UUID journal, long instrument, UUID opening, long owner, int basis) {
        database.sql("""
                INSERT INTO ledger_position_adjustment (id, ledger_id, instrument_id, target_id, target_kind, basis_quantity,
                    replacement_quantity, reason, provenance, recorded_by)
                VALUES (:id, :journal, :instrument, :target, 'OPENING', :basis, 5, 'reason', 'support', :author)
                """).param("id", id).param("journal", journal).param("instrument", instrument).param("target", opening)
                .param("basis", basis).param("author", owner).update();
    }

    private long newFixtureOwner() {
        return database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
    }

    private long newFixtureInstrument(long owner) {
        return database.sql("""
                INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'Fixture', 'RUB') RETURNING id
                """).param("ticker", "F" + owner).query(Long.class).single();
    }

    private void becomePortfolioRuntime() {
        database.sql("SET LOCAL ROLE portfolio_runtime").update();
        assertThat(database.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AMORTIZATION", "REDEMPTION", "DEPOSIT", "WITHDRAWAL", "DIVIDEND", "COUPON",
            "ACCOUNT_FEE", "TAX_PAYMENT", "TAX_REFUND", "BOND_PRINCIPAL_CREDIT"})
    void runtimeRejectsTradeFeeForNonTradeOperation(String kind) {
        assertTradeConstraint(() -> withRuntimeOperation(kind, operation -> {
            insertFeeFixture(operation, "RUB", "-1", "2026-03-03", "SEPARATE");
        }), "ledger_fee_matches_trade_cash");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING_CASH", "WRONG_CURRENCY", "WRONG_DATE", "OVER_CASH", "ACI_FIRST", "FEE_FIRST"})
    void runtimeRejectsInconsistentIncludedBondBuyComponents(String scenario) {
        assertTradeConstraint(() -> withRuntimeOperation("BOND_BUY", operation -> {
            if (!"MISSING_CASH".equals(scenario)) insertTradeCashFixture(operation, "-3000");
            if ("ACI_FIRST".equals(scenario)) insertInterestFixture(operation, "-2000");
            var fee = switch (scenario) {
                case "OVER_CASH" -> "-3001";
                case "ACI_FIRST", "FEE_FIRST" -> "-2000";
                default -> "-100";
            };
            insertFeeFixture(operation, "WRONG_CURRENCY".equals(scenario) ? "USD" : "RUB", fee,
                    "WRONG_DATE".equals(scenario) ? "2026-03-04" : "2026-03-03", "INCLUDED_IN_CASH");
            if ("FEE_FIRST".equals(scenario)) insertInterestFixture(operation, "-2000");
        }), "FEE_FIRST".equals(scenario) ? "ledger_bond_accrued_interest_trade" : "ledger_fee_matches_trade_cash");
    }

    @Test
    void runtimeRejectsOrdinaryBuyFeeLargerThanItsIncludedCash() {
        assertTradeConstraint(() -> withRuntimeOperation("BUY", operation -> {
            insertTradeCashFixture(operation, "-100");
            insertFeeFixture(operation, "RUB", "-101", "2026-03-03", "INCLUDED_IN_CASH");
        }), "ledger_fee_matches_trade_cash");
    }

    @Test
    void runtimeAcceptsIncludedBondBuyComponentsAtCombinedCashLimit() {
        withRuntimeOperation("BOND_BUY", operation -> {
            insertTradeCashFixture(operation, "-3000");
            insertInterestFixture(operation, "-2000");
            insertFeeFixture(operation, "RUB", "-1000", "2026-03-03", "INCLUDED_IN_CASH");
        });
    }

    @Test
    void runtimeAcceptsBondSaleInterestAboveNetCashWithIncludedFee() {
        withRuntimeOperation("BOND_SELL", operation -> {
            insertTradeCashFixture(operation, "40");
            insertFeeFixture(operation, "RUB", "-30", "2026-03-03", "INCLUDED_IN_CASH");
            insertInterestFixture(operation, "50");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SEPARATE", "INCLUDED_IN_CASH"})
    void runtimeRejectsBondSaleInterestAboveItsCashAndIncludedFee(String treatment) {
        assertTradeConstraint(() -> withRuntimeOperation("BOND_SELL", operation -> {
            insertTradeCashFixture(operation, "40");
            insertFeeFixture(operation, "RUB", "-30", "2026-03-03", treatment);
            insertInterestFixture(operation, "SEPARATE".equals(treatment) ? "50" : "71");
        }), "ledger_bond_accrued_interest_trade");
    }

    @ParameterizedTest
    @ValueSource(ints = {TransactionDefinition.ISOLATION_READ_COMMITTED,
            TransactionDefinition.ISOLATION_REPEATABLE_READ})
    void concurrentIncludedBondBuyComponentsCannotCommitAnInvalidSum(int isolation) throws Exception {
        var operation = transaction.execute(status -> {
            var op = createRuntimeFixtureOperation("BOND_BUY");
            insertTradeCashFixture(op, "-3000");
            return op;
        });
        try {
            var snapshots = new CountDownLatch(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var fee = pool.submit(() -> tryConcurrentComponent(operation, isolation, snapshots,
                        () -> insertFeeFixture(operation, "RUB", "-2000", "2026-03-03", "INCLUDED_IN_CASH")));
                var interest = pool.submit(() -> tryConcurrentComponent(operation, isolation, snapshots,
                        () -> insertInterestFixture(operation, "-2000")));
                assertThat(List.of(fee.get(25, TimeUnit.SECONDS),
                        interest.get(25, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            }
            assertThat(database.sql("""
                    SELECT (SELECT count(*) FROM ledger_fee WHERE operation_id = :op)
                         + (SELECT count(*) FROM ledger_bond_accrued_interest WHERE operation_id = :op)
                    """).param("op", operation).query(Long.class).single()).isOne();
        } finally {
            deleteConcurrentTradeFixture(operation);
        }
    }

    private boolean tryConcurrentComponent(UUID operation, int isolation, CountDownLatch snapshots,
                                           Runnable insert) {
        var outer = new TransactionTemplate(transaction.getTransactionManager());
        outer.setIsolationLevel(isolation);
        try {
            outer.executeWithoutResult(status -> {
                database.sql("SET LOCAL ROLE portfolio_runtime").update();
                assertThat(database.sql("SELECT count(*) FROM ledger_fee WHERE operation_id = :op")
                        .param("op", operation).query(Long.class).single()).isZero();
                assertThat(database.sql("SELECT count(*) FROM ledger_bond_accrued_interest WHERE operation_id = :op")
                        .param("op", operation).query(Long.class).single()).isZero();
                snapshots.countDown();
                try {
                    assertThat(snapshots.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
                insert.run();
            });
            return true;
        } catch (DataIntegrityViolationException | ConcurrencyFailureException failure) {
            assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(PSQLException.class, sql -> {
                if ("23514".equals(sql.getSQLState())) {
                    assertThat(sql.getServerErrorMessage().getConstraint())
                            .isIn("ledger_fee_matches_trade_cash", "ledger_bond_accrued_interest_trade");
                } else {
                    assertThat(sql.getSQLState()).isEqualTo("40001");
                }
            });
            return false;
        }
    }

    private void deleteConcurrentTradeFixture(UUID operation) {
        transaction.executeWithoutResult(status -> {
            var ledger = database.sql("SELECT ledger_id FROM ledger_operation WHERE id = :op")
                    .param("op", operation).query(UUID.class).single();
            for (String table : new String[]{"ledger_bond_accrued_interest", "ledger_fee", "ledger_cash_movement", "ledger_bond_event"}) {
                database.sql("DELETE FROM " + table + " WHERE operation_id = :op").param("op", operation).update();
            }
            database.sql("DELETE FROM ledger_operation WHERE id = :op").param("op", operation).update();
            database.sql("DELETE FROM ledger_trade_write_guard WHERE ledger_id = :ledger").param("ledger", ledger).update();
            database.sql("DELETE FROM account_ledger WHERE id = :ledger").param("ledger", ledger).update();
        });
    }

    private void withRuntimeOperation(String kind, Consumer<UUID> body) {
        transaction.executeWithoutResult(status -> {
            var operation = createRuntimeFixtureOperation(kind);
            body.accept(operation);
            status.setRollbackOnly();
        });
    }

    private UUID createRuntimeFixtureOperation(String kind) {
        long owner = database.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
        long instrument = database.sql("""
                INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'Fixture', 'RUB') RETURNING id
                """).param("ticker", "F" + owner).query(Long.class).single();
        var ledger = newBondFixtureLedger(owner);
        database.sql("SET LOCAL ROLE portfolio_runtime").update();
        assertThat(database.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
        var bond = switch (kind) {
            case "BOND_BUY" -> "BUY";
            case "BOND_SELL" -> "SELL";
            case "AMORTIZATION", "REDEMPTION" -> kind;
            default -> null;
        };
        var operation = insertBondFixtureOperation(owner, ledger, bond == null ? kind : "BOND_EVENT");
        if (bond != null) {
            database.sql("""
                    INSERT INTO ledger_bond_event (operation_id, instrument_id, event_kind, effective_date,
                                                   settlement_date, quantity_delta, nominal_currency, nominal_before, nominal_after)
                    VALUES (:op, :instrument, :bond, DATE '2026-03-01',
                        CASE WHEN :bond <> 'AMORTIZATION' THEN DATE '2026-03-02' END,
                        CASE :bond WHEN 'BUY' THEN 1 WHEN 'AMORTIZATION' THEN 0 ELSE -1 END, 'RUB',
                        CASE WHEN :bond IN ('AMORTIZATION', 'REDEMPTION') THEN 1000 END,
                        CASE :bond WHEN 'AMORTIZATION' THEN 666.67 WHEN 'REDEMPTION' THEN 0 ELSE 1000 END)
                    """).param("op", operation).param("instrument", instrument).param("bond", bond).update();
        } else if (!kind.equals("BUY") && !kind.equals("SELL")) {
            insertTradeCashFixture(operation, switch (kind) {
                case "WITHDRAWAL", "ACCOUNT_FEE", "TAX_PAYMENT" -> "-100";
                default -> "100";
            });
        }
        return operation;
    }

    private void insertTradeCashFixture(UUID operation, String amount) {
        assertThat(database.sql("""
                INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                VALUES (:op, 'RUB', :amount, DATE '2026-03-03')
                """).param("op", operation).param("amount", new BigDecimal(amount)).update()).isOne();
    }

    private void insertFeeFixture(UUID operation, String currency, String amount, String day, String treatment) {
        assertThat(database.sql("""
                INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                VALUES (:op, :currency, :amount, :day, :treatment)
                """).param("op", operation).param("currency", currency).param("amount", new BigDecimal(amount))
                .param("day", LocalDate.parse(day)).param("treatment", treatment).update()).isOne();
    }

    private void insertInterestFixture(UUID operation, String amount) {
        assertThat(database.sql("""
                INSERT INTO ledger_bond_accrued_interest (operation_id, currency, amount, cash_date, treatment)
                VALUES (:op, 'RUB', :amount, DATE '2026-03-01', 'INCLUDED_IN_CASH')
                """).param("op", operation).param("amount", new BigDecimal(amount)).update()).isOne();
    }

    private void assertTradeConstraint(Runnable attempt, String constraint) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                failure -> assertThat(failure.getMostSpecificCause())
                        .isInstanceOfSatisfying(PSQLException.class, sql -> {
                            assertThat(sql.getSQLState()).isEqualTo("23514");
                            assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
                        }));
    }

    @Test
    void runtimeCannotFinishBondTradeWithoutItsCashMovement() {
        assertTradeConstraint(() -> withRuntimeOperation("BOND_BUY", operation -> {
            // End-of-transaction checkpoint in a rolled-back test fixture.
            database.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
        }), "ledger_bond_trade_requires_cash");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void runtimeCannotMixBondAndOrdinaryHistoryForOneInstrument(boolean bondFirst) {
        assertTradeConstraint(() -> transaction.executeWithoutResult(status -> {
            var owner = newFixtureOwner();
            var instrument = newFixtureInstrument(owner);
            var journal = newBondFixtureLedger(owner);
            becomePortfolioRuntime();
            var ordinary = insertBondFixtureOperation(owner, journal, "BUY");
            var bond = insertBondFixtureOperation(owner, journal, "BOND_EVENT");
            Runnable ordinaryMovement = () -> database.sql("""
                    INSERT INTO ledger_instrument_movement
                        (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                    VALUES (:op, :instrument, 1, 100, 'RUB', DATE '2026-03-01')
                    """).param("op", ordinary).param("instrument", instrument).update();
            Runnable bondMovement = () -> database.sql("""
                    INSERT INTO ledger_bond_event (operation_id, instrument_id, event_kind, effective_date,
                                                   settlement_date, quantity_delta, nominal_currency, nominal_after)
                    VALUES (:op, :instrument, 'BUY', DATE '2026-03-02', DATE '2026-03-03', 1, 'RUB', 100)
                    """).param("op", bond).param("instrument", instrument).update();
            insertTradeCashFixture(ordinary, "-100");
            if (bondFirst) {
                bondMovement.run();
                insertTradeCashFixture(bond, "-100");
                ordinaryMovement.run();
            } else {
                ordinaryMovement.run();
                bondMovement.run();
            }
            status.setRollbackOnly();
        }), "ledger_instrument_history_mode");
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETE", "MISSING_ORIGIN", "WRONG_JOURNAL", "WRONG_SOURCE", "INCOMPLETE_TRADE"})
    void runtimeCanonicalBrokerFactNeedsScopedEvidenceAndCompleteFacts(String scenario) {
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            long owner = newFixtureOwner();
            becomePortfolioRuntime();
            var journal = newBrokerFixtureJournal(owner);
            var originJournal = scenario.equals("WRONG_JOURNAL") ? newBrokerFixtureJournal(owner) : journal;
            var observation = UUID.randomUUID();
            database.sql("""
                    INSERT INTO ledger_broker_observation (id, ledger_id, external_account_ref, source_method,
                        request_context, payload_format, payload, original_payment_currency, original_payment_text)
                    VALUES (:id, :ledger, 'fixture-account', 'fixture-method', 'fixture-range', 'fixture-binary',
                        decode('0100','hex'), 'RUB', :rawPayment)
                    """).param("id", observation).param("ledger", originJournal)
                    .param("rawPayment", scenario.equals("INCOMPLETE_TRADE") ? "-100" : "100.000000001").update();
            var op = UUID.randomUUID();
            String kind = scenario.equals("INCOMPLETE_TRADE") ? "BUY" : "DEPOSIT";
            String source = scenario.equals("WRONG_SOURCE") ? "MANUAL" : "BROKER";
            database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:op, :ledger, :kind, :source, 'CONFIRMED', :owner)
                    """).param("op", op).param("ledger", journal).param("kind", kind).param("source", source).param("owner", owner).update();
            insertTradeCashFixture(op, kind.equals("BUY") ? "-100" : "100.000000001");
            database.sql("""
                    INSERT INTO ledger_broker_decision (id, ledger_id, observation_id, operation_id, status, basis, request_sha256)
                    VALUES (:id, :ledger, :observation, :op, 'CONFIRMED', 'fixture proof', repeat('a',64))
                    """).param("id", UUID.randomUUID()).param("ledger", journal).param("observation", observation).param("op", op).update();
            if (!scenario.equals("MISSING_ORIGIN")) {
                database.sql("""
                        INSERT INTO ledger_component_origin (ledger_id, operation_id, component, observation_id, mode, source_field)
                        VALUES (:ledger, :op, 'CASH', :observation, 'OBSERVED', 'payment')
                        """).param("ledger", journal).param("op", op).param("observation", observation).update();
            }
            database.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            status.setRollbackOnly();
        });
        switch (scenario) {
            case "COMPLETE" -> attempt.run();
            case "WRONG_SOURCE" -> assertTradeConstraint(attempt, "ledger_operation_matches_source");
            case "WRONG_JOURNAL" -> assertThatThrownBy(attempt::run).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                    failure -> assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(PSQLException.class,
                            sql -> assertThat(sql.getSQLState()).isEqualTo("23503")));
            default -> assertTradeConstraint(attempt, "ledger_operation_requires_evidence");
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_broker_decision").query(Long.class).single()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MATCH", "UNPROVED_TIME", "WRONG_ORIGIN"})
    void runtimeCanReadBackTimedAndCancelledBrokerCashOnlyWithMatchingEvidence(String scenario) {
        var decision = UUID.randomUUID();
        Runnable attempt = () -> transaction.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long owner = newFixtureOwner();
            becomePortfolioRuntime();
            var journal = newBrokerFixtureJournal(owner);
            var original = insertReplayObservation(journal, "BOOKED", "2026-03-03", "100");
            var cancel = insertReplayObservation(journal, "CANCELED", "2026-03-04", null);
            var operation = UUID.randomUUID();
            database.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:op, :journal, 'DEPOSIT', 'BROKER', 'CONFIRMED', :owner)
                    """).param("op", operation).param("journal", journal).param("owner", owner).update();
            insertTradeCashFixture(operation, "100");
            insertReplayDecision(UUID.randomUUID(), journal, operation, original);
            database.sql("""
                    INSERT INTO ledger_component_origin (ledger_id, operation_id, component, observation_id, mode, source_field)
                    VALUES (:journal, :op, 'CASH', :observation, 'OBSERVED', 'payment')
                    """).param("journal", journal).param("op", operation).param("observation", original).update();
            database.sql("""
                    INSERT INTO ledger_effect_time (operation_id, component, time_role, granularity, original_text, basis, effect_day, zone_rules_version)
                    VALUES (:op, 'CASH', 'CASH_BOOKING', 'DATE_ONLY', :original, 'fixture booking day', DATE '2026-03-03', 'fixture')
                    """).param("op", operation).param("original", scenario.equals("UNPROVED_TIME") ? "2026-03-04" : "2026-03-03").update();
            assertThat(database.sql("SELECT amount FROM ledger_replay_monetary_component WHERE operation_id = :op")
                    .param("op", operation).query(BigDecimal.class).single()).isEqualByComparingTo("100");
            insertReplayDecision(decision, journal, operation, cancel);
            database.sql("""
                    INSERT INTO ledger_broker_cancellation (decision_id, operation_id, component, target_observation_id)
                    VALUES (:id, :op, 'CASH', :origin)
                    """).param("id", decision).param("op", operation).param("origin", scenario.equals("WRONG_ORIGIN") ? cancel : original).update();
            database.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            assertThat(database.sql("SELECT original_text FROM ledger_effect_time WHERE operation_id = :op")
                    .param("op", operation).query(String.class).single()).isEqualTo("2026-03-03");
            assertThat(database.sql("SELECT count(*) FROM ledger_replay_monetary_component WHERE operation_id = :op")
                    .param("op", operation).query(Long.class).single()).isZero();
        });
        switch (scenario) {
            case "MATCH" -> attempt.run();
            case "UNPROVED_TIME" -> assertTradeConstraint(attempt, "ledger_effect_time_matches_observation");
            case "WRONG_ORIGIN" -> assertTradeConstraint(attempt, "ledger_broker_cancellation_matches_evidence");
            default -> throw new AssertionError(scenario);
        }
        assertThat(database.sql("SELECT count(*) FROM ledger_broker_cancellation WHERE decision_id = :id")
                .param("id", decision).query(Long.class).single()).isZero();
    }

    private UUID insertReplayObservation(UUID journal, String status, String day, String payment) {
        var id = UUID.randomUUID();
        database.sql("""
                INSERT INTO ledger_broker_observation (id, ledger_id, external_account_ref, source_method, request_context,
                    source_status, source_time_text, payload_format, payload, original_payment_currency, original_payment_text)
                VALUES (:id, :ledger, 'fixture-account', 'fixture-method', 'fixture-range', :status, :day,
                    'fixture-binary', decode('0100','hex'), :currency, :payment)
                """).param("id", id).param("ledger", journal).param("status", status).param("day", day)
                .param("currency", payment == null ? null : "RUB").param("payment", payment).update();
        return id;
    }

    private void insertReplayDecision(UUID id, UUID journal, UUID operation, UUID observation) {
        database.sql("""
                INSERT INTO ledger_broker_decision (id, ledger_id, observation_id, operation_id, status, basis, request_sha256)
                VALUES (:id, :ledger, :observation, :op, 'CONFIRMED', 'fixture proof', repeat('a',64))
                """).param("id", id).param("ledger", journal).param("observation", observation).param("op", operation).update();
    }

    private UUID newBrokerFixtureJournal(long owner) {
        var account = UUID.randomUUID();
        var journal = UUID.randomUUID();
        database.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                .param("id", account).param("owner", owner).update();
        database.sql("INSERT INTO account_ledger (id, account_id) VALUES (:ledger, :account)")
                .param("ledger", journal).param("account", account).update();
        database.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, 'fixture', 'SANDBOX')")
                .param("ledger", journal).update();
        database.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:ledger, 'fixture-account')")
                .param("ledger", journal).update();
        return journal;
    }

    @Test
    void canonicalBrokerEvidenceStorageHasAppendOnlyRuntimeGrants() {
        for (String table : new String[]{"ledger_broker_decision", "ledger_external_link", "ledger_component_origin"}) {
            assertThat(database.sql("SELECT to_regclass(:name)::text").param("name", "public." + table)
                    .query(String.class).optional()).as(table).isPresent();
            assertThat(database.sql("""
                    SELECT privilege_type FROM information_schema.role_table_grants
                    WHERE table_schema = 'public' AND table_name = :table AND grantee = 'portfolio_runtime'
                    """).param("table", table).query(String.class).list()).as(table).containsExactlyInAnyOrder("SELECT", "INSERT");
            assertThat(database.sql("SELECT has_table_privilege('market_runtime', :table, 'SELECT,INSERT,UPDATE,DELETE')")
                    .param("table", "public." + table).query(Boolean.class).single()).isFalse();
        }
    }

    @Test
    void observationStorageExistsWithRuntimeAppendOnlyPermissions() {
        for (String table : new String[]{"ledger_broker_scope", "ledger_broker_account_ref", "ledger_broker_observation", "ledger_observation_external_ref"}) {
            assertThat(database.sql("SELECT to_regclass(:name)::text").param("name", "public." + table)
                    .query(String.class).optional()).as(table).isPresent();
            assertThat(database.sql("""
                    SELECT privilege_type FROM information_schema.role_table_grants
                    WHERE table_schema = 'public' AND table_name = :table AND grantee = 'portfolio_runtime'
                    """).param("table", table).query(String.class).list()).as(table).containsExactlyInAnyOrder("SELECT", "INSERT");
            assertThat(database.sql("SELECT has_table_privilege('market_runtime', :table, 'SELECT,INSERT,UPDATE,DELETE')")
                    .param("table", "public." + table).query(Boolean.class).single()).isFalse();
        }
    }

    private UUID newBondFixtureLedger(long owner) {
        UUID account = UUID.randomUUID();
        UUID ledger = UUID.randomUUID();
        database.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'MANUAL')")
                .param("id", account).param("owner", owner).update();
        database.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", ledger).param("account", account).update();
        return ledger;
    }

    private UUID insertBondFixtureOperation(long owner, UUID ledger, String kind) {
        UUID operation = UUID.randomUUID();
        database.sql("""
                INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                VALUES (:op, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                """).param("op", operation).param("ledger", ledger).param("kind", kind).param("owner", owner).update();
        return operation;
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
            if (statement.startsWith("INSERT INTO ledger_fee")) insertTradeCashFixture(operation, "-100");
            database.sql(statement).param("operation", operation).param("instrument", instrument).param("day", date).update();
            status.setRollbackOnly();
        });
    }
}
