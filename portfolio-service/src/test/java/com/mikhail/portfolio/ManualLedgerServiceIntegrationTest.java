package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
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
import java.time.LocalDate;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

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
