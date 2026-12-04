package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** E0.9a fixture amounts, through real writes and read-time replay on PostgreSQL. */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url="})
class LedgerKt2ReferenceIntegrationTest {
    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final LocalDate DAY = LocalDate.of(2026, 2, 1);
    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    private long owner;
    private long instrument;
    private UUID account;

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @BeforeEach
    void seed() {
        owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", UUID.randomUUID() + "@fixture.invalid").query(Long.class).single();
        instrument = jdbc.sql("INSERT INTO securities (ticker, name, currency) VALUES (:t, 'E0.9a fixture', 'RUB') RETURNING id")
                .param("t", "KT2-" + owner).query(Long.class).single();
        account = ledger.openManualAccount(owner).accountId();
    }

    @Test
    void eqMatchesNativeCashAndCleanCostAndKeepsCapitalizedFeeSeparate() {
        ledger.recordDeposit(owner, account, cash("RUB", "500", 0));
        ledger.recordPurchase(owner, account, new Purchase(instrument, bd("10"), bd("20"), "RUB", DAY.plusDays(1),
                cash("RUB", "-200", 1), fee("RUB", "-2", 1)));
        position(1, "10", "200", "202");
        assertCash(1, Map.of("RUB", "298"));
        ledger.recordSale(owner, account, new Sale(instrument, bd("4"), bd("30"), "RUB", DAY.plusDays(2),
                cash("RUB", "120", 2), fee("RUB", "-1", 2)));
        position(2, "6", "120", "121.2");
        assertCash(2, Map.of("RUB", "417"));

        var payout = ledger.recordDividend(owner, account, cash("RUB", "13", 3));
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", payout).query(Long.class).single()).isZero();
        position(3, "6", "120", "121.2");
        assertCash(3, Map.of("RUB", "430"));
        ledger.recordSale(owner, account, new Sale(instrument, bd("6"), bd("15"), "RUB", DAY.plusDays(4),
                cash("RUB", "90", 4), fee("RUB", "-1", 4)));
        assertClosed(4);
        assertCash(4, Map.of("RUB", "519"));
    }

    @Test
    void bondMatchesReferenceMoneyThroughPurchaseCouponAmortizationAndRedemption() {
        var openingNominal = new Nominal("RUB", bd("1000"));
        var remainingNominal = new Nominal("RUB", bd("600"));
        ledger.recordDeposit(owner, account, cash("RUB", "3000", 0));
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, bd("2"), openingNominal,
                DAY.plusDays(1), DAY.plusDays(2), cash("RUB", "-1974.5", 3),
                Optional.of(new AccruedInterest(cash("RUB", "-24.5", 3), FeeTreatment.INCLUDED_IN_CASH)), fee("RUB", "-1.3", 3)));
        ledger.recordStandaloneCash(owner, account, StandaloneCashKind.COUPON, cash("RUB", "60", 4));
        var amortization = ledger.recordBondAmortization(owner, account, instrument, DAY.plusDays(5), openingNominal, remainingNominal);
        ledger.recordBondPrincipalCash(owner, account, amortization, cash("RUB", "800", 6));
        var redemption = ledger.recordBondRedemption(owner, account, instrument, DAY.plusDays(7), DAY.plusDays(8),
                remainingNominal, bd("2"));
        ledger.recordBondPrincipalCash(owner, account, redemption, cash("RUB", "1200", 9));
        assertBond(1, "2", "0", "1000", "3000");
        assertBond(2, "2", "2", "1000", "3000");
        assertBond(3, "2", "2", "1000", "1024.2");
        assertBond(4, "2", "2", "1000", "1084.2");
        assertBond(5, "2", "2", "600", "1084.2");
        assertBond(6, "2", "2", "600", "1884.2");
        assertBond(7, "0", "2", "0", "1884.2");
        assertBond(8, "0", "0", "0", "1884.2");
        assertBond(9, "0", "0", "0", "3084.2");
        assertThatThrownBy(() -> ledger.recordBondPrincipalCash(owner, account, redemption, cash("RUB", "1200", 9)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already recorded");
        assertCash(9, Map.of("RUB", "3084.2"));
    }

    @Test
    void fxMatchesReferenceNativeLegsAndFeeWithoutChangingSecurities() {
        ledger.recordDeposit(owner, account, cash("RUB", "5000", 0));
        var op = ledger.recordCurrencyExchange(owner, account,
                new CurrencyExchange(cash("RUB", "-1800", 1), cash("USD", "20", 2), fee("RUB", "-3", 1)));
        assertCash(1, Map.of("RUB", "3197"));
        assertCash(2, Map.of("RUB", "3197", "USD", "20"));
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", op).query(Long.class).single()).isZero();
        assertClosed(2);
    }

    private void position(int day, String qty, String clean, String withFee) {
        var snapshot = ledger.positionSnapshot(owner, account, instrument, DAY.plusDays(day));
        assertThat(snapshot.quantityStatus()).isEqualTo(QuantityStatus.ESTABLISHED);
        assertThat(snapshot.position().quantity()).isEqualByComparingTo(qty);
        var actual = snapshot.position().basis().orElseThrow();
        assertThat(actual.currency()).isEqualTo("RUB");
        var acquisition = actual.acquisitionCost();
        var total = actual.totalCost().orElseThrow();
        assertThat(new BigDecimal(acquisition.numerator())).isEqualByComparingTo(bd(clean).multiply(new BigDecimal(acquisition.denominator())));
        assertThat(new BigDecimal(total.numerator())).isEqualByComparingTo(bd(withFee).multiply(new BigDecimal(total.denominator())));
    }

    private void assertClosed(int day) {
        var snapshot = ledger.positionSnapshot(owner, account, instrument, DAY.plusDays(day));
        assertThat(snapshot.quantityStatus()).isEqualTo(QuantityStatus.ESTABLISHED);
        assertThat(snapshot.position().quantity()).isZero();
        assertThat(snapshot.position().basis()).isEmpty();
    }

    private void assertBond(int day, String qty, String settled, String nominal, String cash) {
        var position = ledger.bondPosition(owner, account, instrument, DAY.plusDays(day));
        assertThat(position.quantity()).isEqualByComparingTo(qty);
        assertThat(position.settledQuantity()).isEqualByComparingTo(settled);
        assertThat(position.nominal().orElseThrow().amount()).isEqualByComparingTo(nominal);
        assertCash(day, Map.of("RUB", cash));
    }

    private void assertCash(int day, Map<String, String> expected) {
        var actual = ledger.cashTotals(owner, account, DAY.plusDays(day));
        assertThat(actual.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((currency, amount) -> assertThat(actual.get(currency)).isEqualByComparingTo(amount));
    }

    private static BigDecimal bd(String value) { return new BigDecimal(value); }
    private static Cash cash(String currency, String amount, int day) { return new Cash(currency, bd(amount), DAY.plusDays(day)); }
    private static Optional<Fee> fee(String currency, String amount, int day) {
        return Optional.of(new Fee(cash(currency, amount, day), FeeTreatment.SEPARATE));
    }
}
