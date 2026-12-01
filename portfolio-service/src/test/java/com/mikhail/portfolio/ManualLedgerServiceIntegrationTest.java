package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest
class ManualLedgerServiceIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final LocalDate TRADE_DAY = LocalDate.of(2026, 11, 16);
    private static final LocalDate CASH_DAY = TRADE_DAY.plusDays(2);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired private JdbcClient jdbc;
    @Autowired private ManualLedgerService ledger;
    private long owner;
    private long instrument;

    @BeforeEach
    void seedSyntheticOwnerAndInstrument() {
        owner = newOwner();
        instrument = jdbc.sql("""
                INSERT INTO securities(ticker, name, currency) VALUES (:ticker, 'Fixture instrument', 'RUB') RETURNING id
                """).param("ticker", "L" + owner).query(Long.class).single();
    }

    @Test
    void manualAccountHasOneStableLedgerIndependentOfPortfolios() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual account has a stored journal").isNotNull();
        assertThat(account.accountId()).isNotEqualTo(account.ledgerId());
        assertThat(jdbc.sql("SELECT account_id FROM account_ledger WHERE id = :id").param("id", account.ledgerId())
                .query(UUID.class).single()).isEqualTo(account.accountId());
        assertThat(jdbc.sql("SELECT owner_id FROM ledger_account WHERE id = :id").param("id", account.accountId())
                .query(Long.class).single()).isEqualTo(owner);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :a)")
                .param("id", UUID.randomUUID()).param("a", account.accountId()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM portfolio WHERE owner_id = :owner")
                .param("owner", owner).query(Long.class).single()).isZero();
    }

    @Test
    void depositMovesOnlyNativeCashWithoutRounding() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for deposit").isNotNull();
        UUID operation = ledger.recordDeposit(owner, account.accountId(), cash("RUB", "1000.000000001", CASH_DAY));
        assertThat(operation).isNotNull();
        assertThat(ledger.cashTotals(owner, account.accountId())).hasSize(1).containsEntry("RUB", amount("1000.000000001"));
        assertThat(jdbc.sql("SELECT kind || ':' || source || ':' || status FROM ledger_operation WHERE id = :id")
                .param("id", operation).query(String.class).single()).isEqualTo("DEPOSIT:MANUAL:CONFIRMED");
        assertThat(jdbc.sql("SELECT recorded_by FROM ledger_operation WHERE id = :id")
                .param("id", operation).query(Long.class).single()).isEqualTo(owner);
        assertThat(jdbc.sql("SELECT cash_date FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", operation).query(LocalDate.class).single()).isEqualTo(CASH_DAY);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", operation).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_fee WHERE operation_id = :id")
                .param("id", operation).query(Long.class).single()).isZero();
    }

    @Test
    void dividendCreditsOnlyCashWithoutInventingAnInstrumentMovement() {
        var account = ledger.openManualAccount(owner);
        ledger.recordDeposit(owner, account.accountId(), cash("RUB", "1000", CASH_DAY));
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-300", CASH_DAY), Optional.empty()));
        var positionBefore = ledger.position(owner, account.accountId(), instrument);
        var dividend = cash("RUB", "100.000000001", CASH_DAY.plusDays(5));

        UUID operation = ledger.recordDividend(owner, account.accountId(), dividend);

        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyEntriesOf(
                java.util.Map.of("RUB", amount("800.000000001")));
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(positionBefore);
        assertPostedCashOnly(operation, "DIVIDEND", dividend);
    }

    @Test
    void withdrawalDebitsOnlyItsOwnCurrencyWithoutChangingPosition() {
        var account = ledger.openManualAccount(owner);
        ledger.recordDeposit(owner, account.accountId(), cash("RUB", "1000", CASH_DAY));
        ledger.recordDeposit(owner, account.accountId(), cash("USD", "30", CASH_DAY));
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-300", CASH_DAY), Optional.empty()));
        var positionBefore = ledger.position(owner, account.accountId(), instrument);
        var withdrawal = cash("USD", "-12.345678901", CASH_DAY.plusDays(8));

        UUID operation = ledger.recordWithdrawal(owner, account.accountId(), withdrawal);

        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyInAnyOrderEntriesOf(
                java.util.Map.of("RUB", amount("700"), "USD", amount("17.654321099")));
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(positionBefore);
        assertPostedCashOnly(operation, "WITHDRAWAL", withdrawal);
    }

    @Test
    void rejectsCashOnlyOperationsWithWrongDirectionBeforeAppending() {
        var account = ledger.openManualAccount(owner);
        assertThatThrownBy(() -> ledger.recordDividend(owner, account.accountId(), cash("RUB", "-10", CASH_DAY)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("inflow");
        assertThatThrownBy(() -> ledger.recordWithdrawal(owner, account.accountId(), cash("RUB", "10", CASH_DAY)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outflow");
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Test
    void deniesCashOnlyWritesToAnotherOwnersAccount() {
        var account = ledger.openManualAccount(owner);
        long other = newOwner();
        assertThatThrownBy(() -> ledger.recordDividend(other, account.accountId(), cash("RUB", "10", CASH_DAY)))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ledger.recordWithdrawal(other, account.accountId(), cash("RUB", "-10", CASH_DAY)))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Autowired private javax.sql.DataSource reviewDataSource;

    @ParameterizedTest
    @ValueSource(strings = {"DIVIDEND", "WITHDRAWAL"})
    void databaseRejectsContradictoryCashDirectionWithoutPersistingEitherLeg(String kind) {
        var account = ledger.openManualAccount(owner);
        ledger.recordDeposit(owner, account.accountId(), cash("RUB", "100", CASH_DAY));
        var wrongAmount = amount("DIVIDEND".equals(kind) ? "-40" : "40");
        var outer = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        var op = UUID.randomUUID();
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            jdbc.sql("CREATE ROLE portfolio_runtime").update();
            var connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(reviewDataSource);
            try {
                org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                        new org.springframework.core.io.ClassPathResource("db/roles/V8__manual_ledger_privileges.sql"));
            } finally {
                org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, reviewDataSource);
            }
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
            jdbc.sql("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                    VALUES (:id, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                    """).param("id", op).param("ledger", account.ledgerId()).param("kind", kind)
                    .param("owner", owner).update();
            jdbc.sql("""
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    VALUES (:id, 'RUB', :amount, :day)
                    """).param("id", op).param("amount", wrongAmount).param("day", CASH_DAY).update();
            // Keep the baseline counterexamples independent even when an invalid INSERT succeeds.
            status.setRollbackOnly();
        })).as("storage must reject %s with signed %s", kind, wrongAmount)
                .isInstanceOfSatisfying(DataIntegrityViolationException.class, rejected ->
                        assertThat(rejected.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class, sql -> {
                            assertThat(sql.getSQLState()).isEqualTo("23514");
                            assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_cash_movement_kind_direction");
                        }));
        assertThat(operationCount(account.ledgerId())).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", op).query(Long.class).single()).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId()).get("RUB")).isEqualByComparingTo("100");
    }

    private void assertPostedCashOnly(UUID operation, String kind, Cash expectedCash) {
        assertThat(jdbc.sql("""
                SELECT kind || ':' || source || ':' || status FROM ledger_operation
                WHERE id = :id AND recorded_by = :owner
                """).param("id", operation).param("owner", owner).query(String.class).single())
                .isEqualTo(kind + ":MANUAL:CONFIRMED");
        assertThat(jdbc.sql("""
                SELECT currency, amount, cash_date FROM ledger_cash_movement WHERE operation_id = :id
                """).param("id", operation).query((rs, row) -> new Cash(rs.getString("currency"),
                        rs.getBigDecimal("amount"), rs.getObject("cash_date", LocalDate.class))).single())
                .isEqualTo(expectedCash);
        assertThat(jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_instrument_movement WHERE operation_id = :id)
                    OR EXISTS (SELECT 1 FROM ledger_fee WHERE operation_id = :id)
                """).param("id", operation).query(Boolean.class).single()).isFalse();
    }

    @Test
    void purchasePreservesIndependentCashAndTradeDatesAndAmounts() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for purchase").isNotNull();
        var purchase = purchase(instrument, cash("RUB", "-60.130000001", CASH_DAY), Optional.empty());
        UUID id = ledger.recordPurchase(owner, account.accountId(), purchase);
        assertThat(ledger.cashTotals(owner, account.accountId())).hasSize(1).containsEntry("RUB", amount("-60.130000001"));
        assertThat(jdbc.sql("""
                SELECT i.trade_date, c.cash_date, i.quantity, i.unit_price, i.instrument_id
                FROM ledger_instrument_movement i JOIN ledger_cash_movement c USING (operation_id)
                WHERE i.operation_id = :id
                """).param("id", id).query((rs, n) -> new Readback(rs.getObject(1, LocalDate.class),
                        rs.getObject(2, LocalDate.class), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getLong(5))).single())
                .isEqualTo(new Readback(TRADE_DAY, CASH_DAY, amount("3"), amount("19.90"), instrument));
        assertThat(jdbc.sql("SELECT count(*) FROM position WHERE ticker = :ticker")
                .param("ticker", "L" + owner).query(Long.class).single()).isZero();
    }

    @Test
    void separateFeeMovesCashOnceInItsOwnCurrency() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for a separate fee").isNotNull();
        ledger.recordDeposit(owner, account.accountId(), cash("RUB", "1000", CASH_DAY));
        var fee = new Fee(cash("USD", "-0.123456789", CASH_DAY.plusDays(1)), FeeTreatment.SEPARATE);
        UUID op = ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-100", CASH_DAY), Optional.of(fee)));
        assertThat(ledger.cashTotals(owner, account.accountId())).hasSize(2)
                .containsEntry("RUB", amount("900")).containsEntry("USD", amount("-0.123456789"));
        assertThat(jdbc.sql("SELECT cash_date FROM ledger_fee WHERE operation_id = :id")
                .param("id", op).query(LocalDate.class).single()).isEqualTo(CASH_DAY.plusDays(1));
    }

    @Test
    void includedFeeIsKeptWithoutADuplicateCashEffect() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for an included fee").isNotNull();
        ledger.recordDeposit(owner, account.accountId(), cash("RUB", "1000", CASH_DAY));
        var fee = new Fee(cash("RUB", "-1.23", CASH_DAY), FeeTreatment.INCLUDED_IN_CASH);
        UUID op = ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-101.23", CASH_DAY), Optional.of(fee)));
        assertThat(ledger.cashTotals(owner, account.accountId())).hasSize(1).containsEntry("RUB", amount("898.77"));
        assertThat(jdbc.sql("SELECT amount FROM ledger_fee WHERE operation_id = :id")
                .param("id", op).query(BigDecimal.class).single()).isEqualTo(amount("-1.23"));
    }

    @Test
    void rejectsUnprovenIncludedFeeWithDifferentCashDate() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for validation").isNotNull();
        var fee = new Fee(cash("RUB", "-1.23", CASH_DAY.plusDays(1)), FeeTreatment.INCLUDED_IN_CASH);
        var purchase = purchase(instrument, cash("RUB", "-101.23", CASH_DAY), Optional.of(fee));
        assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(), purchase)).isInstanceOf(IllegalArgumentException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
    }

    @Test
    void unknownInstrumentRollsBackWholeOperation() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("manual ledger is available for transaction rollback").isNotNull();
        var purchase = purchase(Long.MAX_VALUE, cash("RUB", "-99", CASH_DAY), Optional.empty());
        assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(), purchase))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Test
    void rejectsBothReadingAndWritingAnotherOwnersAccount() {
        var account = ledger.openManualAccount(owner);
        assertThat(account).as("one owner has an account and the other does not").isNotNull();
        long other = newOwner();
        var deposit = cash("RUB", "10", CASH_DAY);
        assertThatThrownBy(() -> ledger.recordDeposit(other, account.accountId(), deposit)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ledger.cashTotals(other, account.accountId())).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ledger.cashTotals(other, UUID.randomUUID())).isInstanceOf(NoSuchElementException.class);
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-999999999-01-01", "-4713-12-31", "+5874898-01-01", "+999999999-12-31"})
    void rejectsUnrepresentableCashTradeAndFeeDatesBeforeWriting(String rawDate) {
        var account = ledger.openManualAccount(owner);
        var date = LocalDate.parse(rawDate);
        var validCash = cash("RUB", "-100", CASH_DAY);
        assertSoftly(softly -> {
            softly.assertThatThrownBy(() -> ledger.recordDeposit(owner, account.accountId(), cash("RUB", "10", date)))
                    .as("cash date %s", date).isInstanceOf(IllegalArgumentException.class);
            softly.assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(),
                            new Purchase(instrument, amount("2"), amount("50"), "RUB", date, validCash, Optional.empty())))
                    .as("trade date %s", date).isInstanceOf(IllegalArgumentException.class);
            softly.assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(), purchase(instrument, validCash,
                            Optional.of(new Fee(cash("RUB", "-1", date), FeeTreatment.SEPARATE)))))
                    .as("fee date %s", date).isInstanceOf(IllegalArgumentException.class);
            softly.assertThat(operationCount(account.ledgerId())).as("no movements persisted").isZero();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"-4712-01-01", "+5874897-12-31"})
    void roundTripsFiniteDatesAtSupportedBoundaries(String rawDate) {
        var account = ledger.openManualAccount(owner);
        var date = LocalDate.parse(rawDate);
        UUID id = ledger.recordDeposit(owner, account.accountId(), cash("RUB", "10", date));
        assertThat(jdbc.sql("SELECT cash_date FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", id).query(LocalDate.class).single()).isEqualTo(date);
    }

    @Test
    void partialSaleUsesWeightedBasisAndRetainsPurchaseCommissionAsSeparateComponent() {
        var account = ledger.openManualAccount(owner);
        var firstFee = new Fee(cash("RUB", "-10", CASH_DAY), FeeTreatment.INCLUDED_IN_CASH);
        var secondFee = new Fee(cash("RUB", "-30", CASH_DAY.plusDays(1)), FeeTreatment.SEPARATE);
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("10"), amount("100"),
                "RUB", TRADE_DAY, cash("RUB", "-1010", CASH_DAY), Optional.of(firstFee)));
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("10"), amount("120"),
                "RUB", TRADE_DAY.plusDays(1), cash("RUB", "-1200", CASH_DAY.plusDays(1)), Optional.of(secondFee)));

        var sale = new Sale(instrument, amount("5"), amount("140"), "RUB", TRADE_DAY.plusDays(2),
                cash("RUB", "698", CASH_DAY.plusDays(2)),
                Optional.of(new Fee(cash("RUB", "-2", CASH_DAY.plusDays(2)), FeeTreatment.INCLUDED_IN_CASH)));
        UUID op = ledger.recordSale(owner, account.accountId(), sale);
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", op).query(BigDecimal.class).single()).isEqualByComparingTo("-5");
        assertThat(ledger.cashTotals(owner, account.accountId()).get("RUB")).isEqualByComparingTo("-1542");
        var position = ledger.position(owner, account.accountId(), instrument);
        assertThat(position.quantity()).isEqualByComparingTo("15");
        var basis = position.basis().orElseThrow();
        assertThat(basis.currency()).isEqualTo("RUB");
        assertThat(basis.acquisitionCost().toDecimal(2)).isEqualByComparingTo("1650");
        assertThat(basis.capitalizedPurchaseFee().orElseThrow().toDecimal(2)).isEqualByComparingTo("30");
        assertThat(basis.totalCost().orElseThrow().toDecimal(2)).isEqualByComparingTo("1680");
    }

    @Test
    void retainsExactFractionsAndStartsFreshAfterFullClose() {
        var account = ledger.openManualAccount(owner);
        var buyFee = new Fee(cash("RUB", "-1", CASH_DAY), FeeTreatment.INCLUDED_IN_CASH);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-11", CASH_DAY),
                Optional.of(buyFee)));
        ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY.plusDays(1)));
        var basis = ledger.position(owner, account.accountId(), instrument).basis().orElseThrow();
        assertThat(basis.totalCost().orElseThrow().numerator()).isEqualTo(BigInteger.valueOf(22));
        assertThat(basis.totalCost().orElseThrow().denominator()).isEqualTo(BigInteger.valueOf(3));
        assertThat(basis.capitalizedPurchaseFee().orElseThrow().numerator()).isEqualTo(BigInteger.TWO);
        assertThat(basis.capitalizedPurchaseFee().orElseThrow().denominator()).isEqualTo(BigInteger.valueOf(3));

        ledger.recordSale(owner, account.accountId(), sale("2", TRADE_DAY.plusDays(1)));
        var closed = ledger.position(owner, account.accountId(), instrument);
        assertThat(closed.quantity()).isZero();
        assertThat(closed.basis()).isEmpty();
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("2"), amount("40"),
                "RUB", TRADE_DAY.plusDays(2), cash("RUB", "-80", CASH_DAY.plusDays(2)), Optional.empty()));
        var reopened = ledger.position(owner, account.accountId(), instrument);
        assertThat(reopened.quantity()).isEqualByComparingTo("2");
        assertThat(reopened.basis().orElseThrow().totalCost().orElseThrow().toDecimal(2)).isEqualByComparingTo("80");
        assertThat(reopened.basis().orElseThrow().capitalizedPurchaseFee().orElseThrow().numerator()).isZero();
    }

    @Test
    void preservesQuantityAndCashWhenForeignFeeMakesBasisUnknown() {
        var account = ledger.openManualAccount(owner);
        var fee = new Fee(cash("USD", "-1", CASH_DAY), FeeTreatment.SEPARATE);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-11", CASH_DAY),
                Optional.of(fee)));
        ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY.plusDays(1)));
        var position = ledger.position(owner, account.accountId(), instrument);
        assertThat(position.quantity()).isEqualByComparingTo("2");
        var basis = position.basis().orElseThrow();
        assertThat(basis.acquisitionCost().numerator()).isEqualTo(BigInteger.valueOf(22));
        assertThat(basis.acquisitionCost().denominator()).isEqualTo(BigInteger.valueOf(3));
        assertThat(basis.capitalizedPurchaseFee()).isEmpty();
        assertThat(basis.totalCost()).isEmpty();
        assertThat(ledger.cashTotals(owner, account.accountId())).containsEntry("USD", amount("-1"))
                .containsEntry("RUB", amount("-1"));
    }

    @Test
    void refusesOversaleWithoutPersistingAnyLeg() {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-11", CASH_DAY),
                Optional.empty()));
        assertThatThrownBy(() -> ledger.recordSale(owner, account.accountId(), sale("4", TRADE_DAY.plusDays(1))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exceeds recorded holdings");
        assertThat(operationCount(account.ledgerId())).isOne();
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("3");
        assertThat(ledger.cashTotals(owner, account.accountId())).containsEntry("RUB", amount("-11"));
    }

    @Test
    void refusesUnprovenOrderInBothTradeDirections() {
        var account = ledger.openManualAccount(owner);
        var buy = purchase(instrument, cash("RUB", "-11", CASH_DAY), Optional.empty());
        ledger.recordPurchase(owner, account.accountId(), buy);
        assertThatThrownBy(() -> ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("date-only");
        ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY.plusDays(1)));
        assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(), buy))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("replay");
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
    }

    @Test
    void deniesAnotherOwnerBothSaleAndProjection() {
        var account = ledger.openManualAccount(owner);
        long other = newOwner();
        assertThatThrownBy(() -> ledger.recordSale(other, account.accountId(), sale("1", TRADE_DAY)))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ledger.position(other, account.accountId(), instrument))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
    }

    @Test
    void competingSalesCannotBothSpendTheSameHoldings() throws Exception {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-11", CASH_DAY),
                Optional.empty()));
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> sell = () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Sale was not released");
            }
            try {
                ledger.recordSale(owner, account.accountId(), sale("2", TRADE_DAY.plusDays(1)));
                return true;
            } catch (IllegalArgumentException e) {
                assertThat(e).hasMessageContaining("exceeds recorded holdings");
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(sell);
            var second = pool.submit(sell);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("1");
    }

    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Test
    void reviewForeignFeeMustNotHideProvenNativeAcquisitionCost() {
        var account = ledger.openManualAccount(owner);
        var fee = new Fee(cash("USD", "-1", CASH_DAY), FeeTreatment.SEPARATE);
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("3"), amount("30"),
                "RUB", TRADE_DAY, cash("RUB", "-90", CASH_DAY), Optional.of(fee)));
        ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY.plusDays(1)));
        var position = ledger.position(owner, account.accountId(), instrument);
        assertThat(position.quantity()).isEqualByComparingTo("2");
        assertThat(ledger.cashTotals(owner, account.accountId())).containsEntry("USD", amount("-1"))
                .containsEntry("RUB", amount("-80"));
        assertThat(position.basis().map(basis -> basis.acquisitionCost().toDecimal(2)))
                .as("known 60 RUB acquisition component survives unconvertible USD fee")
                .contains(amount("60.00"));
        var basis = position.basis().orElseThrow();
        assertThat(basis.capitalizedPurchaseFee()).isEmpty();
        assertThat(basis.totalCost()).isEmpty();
    }

    @Test
    void reviewConflictingKindAndQuantityCannotSilentlyChangePosition() {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-90", CASH_DAY),
                Optional.empty()));
        var operation = UUID.randomUUID();
        var write = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        try {
            write.executeWithoutResult(status -> {
                jdbc.sql("""
                        INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                        VALUES (:id, :ledger, 'BUY', 'MANUAL', 'CONFIRMED', :owner)
                        """).param("id", operation).param("ledger", account.ledgerId()).param("owner", owner).update();
                jdbc.sql("""
                        INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                        VALUES (:id, 'RUB', -11, :day)
                        """).param("id", operation).param("day", CASH_DAY.plusDays(1)).update();
                jdbc.sql("""
                        INSERT INTO ledger_instrument_movement
                            (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                        VALUES (:id, :instrument, -1, 11, 'RUB', :day)
                        """).param("id", operation).param("instrument", instrument).param("day", TRADE_DAY.plusDays(1)).update();
            });
        } catch (DataIntegrityViolationException rejected) {
            return;
        }
        var witness = new java.util.concurrent.atomic.AtomicReference<BigDecimal>();
        var problem = org.assertj.core.api.Assertions.catchThrowable(() ->
                witness.set(ledger.position(owner, account.accountId(), instrument).quantity()));
        assertThat(problem).as("database accepted conflicting BUY -1; projection returned quantity %s instead of rejecting conflict",
                witness.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("conflicts");
        assertThatThrownBy(() -> ledger.recordSale(owner, account.accountId(), sale("1", TRADE_DAY.plusDays(2))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("conflicts");
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
    }

    @Test
    void rejectsSecondSaleFromAnOlderRepeatableReadSnapshot() throws Exception {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-90", CASH_DAY),
                Optional.empty()));
        var snapshots = new CountDownLatch(2);
        java.util.concurrent.Callable<Boolean> sell = () -> {
            var outer = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            outer.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
            try {
                return outer.execute(status -> {
                    assertThat(jdbc.sql("SHOW transaction_isolation").query(String.class).single()).isEqualTo("repeatable read");
                    assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("3");
                    snapshots.countDown();
                    try {
                        if (!snapshots.await(15, TimeUnit.SECONDS)) throw new AssertionError("did not establish both snapshots");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    ledger.recordSale(owner, account.accountId(), sale("2", TRADE_DAY.plusDays(1)));
                    return true;
                });
            } catch (IllegalArgumentException | org.springframework.dao.ConcurrencyFailureException rejected) {
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(sell);
            var second = pool.submit(sell);
            var outcomes = java.util.List.of(first.get(25, TimeUnit.SECONDS), second.get(25, TimeUnit.SECONDS));
            var persistedSales = jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id = :ledger AND kind = 'SELL'")
                    .param("ledger", account.ledgerId()).query(Long.class).single();
            assertThat(outcomes).as("concurrent repeatable-read outcomes, committed sales=%s", persistedSales)
                    .containsExactlyInAnyOrder(true, false);
            assertThat(persistedSales).isOne();
            assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("1");
        }
    }

    @Test
    void preservesComparableFeePartUntilThePositionWithForeignFeesIsClosed() {
        var account = ledger.openManualAccount(owner);
        var nativeFee = new Fee(cash("RUB", "-3", CASH_DAY), FeeTreatment.INCLUDED_IN_CASH);
        var foreignFee = new Fee(cash("USD", "-1", CASH_DAY.plusDays(1)), FeeTreatment.SEPARATE);
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("3"), amount("30"),
                "RUB", TRADE_DAY, cash("RUB", "-93", CASH_DAY), Optional.of(nativeFee)));
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("3"), amount("30"),
                "RUB", TRADE_DAY.plusDays(1), cash("RUB", "-90", CASH_DAY.plusDays(1)), Optional.of(foreignFee)));
        ledger.recordSale(owner, account.accountId(), sale("2", TRADE_DAY.plusDays(2)));
        var basis = ledger.position(owner, account.accountId(), instrument).basis().orElseThrow();
        assertThat(basis.acquisitionCost().toDecimal(2)).isEqualByComparingTo("120");
        assertThat(basis.knownCapitalizedPurchaseFee().toDecimal(2)).isEqualByComparingTo("2");
        assertThat(basis.capitalizedPurchaseFee()).isEmpty();
        assertThat(basis.totalCost()).isEmpty();

        ledger.recordSale(owner, account.accountId(), sale("4", TRADE_DAY.plusDays(2)));
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("2"), amount("40"),
                "RUB", TRADE_DAY.plusDays(3), cash("RUB", "-80", CASH_DAY.plusDays(3)), Optional.empty()));
        var reopened = ledger.position(owner, account.accountId(), instrument).basis().orElseThrow();
        assertThat(reopened.capitalizedPurchaseFee().orElseThrow().numerator()).isZero();
        assertThat(reopened.totalCost().orElseThrow().toDecimal(2)).isEqualByComparingTo("80");
    }

    private Sale sale(String quantity, LocalDate tradeDate) {
        return new Sale(instrument, amount(quantity), amount("10"), "RUB", tradeDate,
                cash("RUB", "10", tradeDate.plusDays(2)), Optional.empty());
    }

    private long newOwner() {
        return jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'test-fixture') RETURNING id")
                .param("email", UUID.randomUUID() + "@example.invalid").query(Long.class).single();
    }

    private long operationCount(UUID ledgerId) {
        return jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id = :id")
                .param("id", ledgerId).query(Long.class).single();
    }

    private static Cash cash(String currency, String value, LocalDate day) {
        return new Cash(currency, amount(value), day);
    }

    private static Purchase purchase(long instrument, Cash cash, Optional<Fee> fee) {
        return new Purchase(instrument, amount("3"), amount("19.90"), "RUB", TRADE_DAY, cash, fee);
    }

    private static BigDecimal amount(String value) {
        return new BigDecimal(value);
    }

    private record Readback(LocalDate tradeDate, LocalDate cashDate, BigDecimal quantity, BigDecimal price, long instrument) {}
}
