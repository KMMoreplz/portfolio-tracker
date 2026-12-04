package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import com.mikhail.portfolio.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url="})
@AutoConfigureMockMvc(printOnlyOnFailure = false, print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
class LedgerReplayIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final LocalDate BUY_DAY = LocalDate.of(2026, 11, 16);
    @Autowired private ManualLedgerService ledger;
    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private JwtService jwt;
    private long owner;
    private long instrument;
    private String bearer;
    private ManualLedgerService.Account account;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @BeforeEach
    void seed() {
        var email = UUID.randomUUID() + "@example.invalid";
        owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", email).query(Long.class).single();
        instrument = jdbc.sql("INSERT INTO securities(ticker, name, currency) VALUES (:ticker, 'Fixture', 'RUB') RETURNING id")
                .param("ticker", "R" + owner).query(Long.class).single();
        bearer = "Bearer " + jwt.issueToken(email, owner);
        account = ledger.openManualAccount(owner);
    }

    @Test
    void cancelsFullSaleWithoutDeletingFactsAndRestoresPositionAndCashOnOriginalDates() throws Exception {
        var sellDay = BUY_DAY.plusDays(2);
        var saleCashDay = BUY_DAY.plusDays(4);
        var saleFeeDay = BUY_DAY.plusDays(6);
        var buy = ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, bd("3"), bd("10"),
                "RUB", BUY_DAY, cash("-30", BUY_DAY.plusDays(1)), Optional.of(fee("-1", BUY_DAY.plusDays(1)))));
        var sell = ledger.recordSale(owner, account.accountId(), new Sale(instrument, bd("3"), bd("15"),
                "RUB", sellDay, cash("45", saleCashDay), Optional.of(fee("-2", saleFeeDay))));
        assertPosition(sellDay.minusDays(1), "3", "31");
        assertPosition(sellDay, "0", null);
        assertCash(saleCashDay.minusDays(1), "-31");
        assertCash(saleCashDay, "14");
        assertCash(saleFeeDay, "12");

        var command = UUID.randomUUID();
        var path = base() + "/operations/" + sell + "/revisions";
        var payload = """
                {"commandId":"%s","expectedVersion":"%s","action":"CANCEL","reason":"duplicate manual sale"}
                """.formatted(command, sell);
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path).header("Authorization", bearer).contentType("application/json").content(payload))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.versionId").value(command.toString()));
            assertPosition(sellDay.minusDays(1), "3", "31");
            assertPosition(sellDay, "3", "31");
            assertCash(saleCashDay.minusDays(1), "-31");
            assertCash(saleCashDay, "-31");
            assertCash(saleFeeDay, "-31");
        }
        mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.originalVersionId").value(sell.toString()))
                .andExpect(jsonPath("$.revisions.length()").value(1))
                .andExpect(jsonPath("$.revisions[0].action").value("CANCEL"))
                .andExpect(jsonPath("$.revisions[0].previousVersionId").value(sell.toString()));
        assertThat(jdbc.sql("SELECT id FROM ledger_operation WHERE ledger_id = :ledger")
                .param("ledger", account.ledgerId()).query(UUID.class).list()).containsExactlyInAnyOrder(buy, sell);
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", sell).query(BigDecimal.class).single()).isEqualByComparingTo("-3");
        assertThat(jdbc.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", sell).query(BigDecimal.class).single()).isEqualByComparingTo("45");
        assertThat(jdbc.sql("SELECT amount FROM ledger_fee WHERE operation_id = :id")
                .param("id", sell).query(BigDecimal.class).single()).isEqualByComparingTo("-2");
    }

    @Test
    void replacesEarlyBuyAcrossEconomicAndCashDatesAndRejectsImpossibleOrUnauthorizedCorrections() throws Exception {
        var oldCashDay = BUY_DAY.plusDays(2);
        var newDay = BUY_DAY.plusDays(1);
        var newCashDay = BUY_DAY.plusDays(3);
        var newFeeDay = BUY_DAY.plusDays(4);
        var sellDay = BUY_DAY.plusDays(5);
        var buy = ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, bd("3"), bd("10"),
                "RUB", BUY_DAY, cash("-30", oldCashDay), Optional.empty()));
        var sell = ledger.recordSale(owner, account.accountId(), new Sale(instrument, bd("2"), bd("20"),
                "RUB", sellDay, cash("40", sellDay.plusDays(1)), Optional.empty()));
        var deposit = ledger.recordDeposit(owner, account.accountId(), new Cash("USD", bd("100"), BUY_DAY));
        assertPosition(BUY_DAY.minusDays(1), "0", null);
        assertPosition(BUY_DAY, "3", "30");
        assertPosition(sellDay, "1", "10");
        assertCash(oldCashDay, "-30");
        var path = base() + "/operations/" + buy + "/revisions";
        var command = UUID.randomUUID();
        var replacement = """
                {"commandId":"%s","expectedVersion":"%s","action":"REPLACE","reason":"corrected execution",
                 "trade":{"quantity":"4","unitPrice":"12.5","priceCurrency":"RUB","tradeDate":"%s",
                 "cash":{"amount":"-50","currency":"RUB","date":"%s"},
                 "fee":{"cash":{"amount":"-2","currency":"RUB","date":"%s"},"treatment":"SEPARATE"}}}
                """.formatted(command, buy, newDay, newCashDay, newFeeDay);
        var otherEmail = UUID.randomUUID() + "@example.invalid";
        var other = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", otherEmail).query(Long.class).single();
        var otherBearer = "Bearer " + jwt.issueToken(otherEmail, other);
        mvc.perform(post(path).header("Authorization", otherBearer).contentType("application/json").content(replacement))
                .andExpect(status().isNotFound());
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json")
                        .content(replacement.replace("\"quantity\":\"4\"", "\"quantity\":4")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json")
                        .content(replacement.replace("\"quantity\":\"4\"", "\"quantity\":\"1\"")))
                .andExpect(status().isConflict());
        assertPosition(sellDay, "1", "10");
        assertCash(oldCashDay, "-30");
        assertThat(operations()).containsExactlyInAnyOrder(buy, sell, deposit);

        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path).header("Authorization", bearer).contentType("application/json").content(replacement))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.versionId").value(command.toString()));
        }
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json")
                .content(replacement.replace("corrected execution", "different action with same command")))
                .andExpect(status().isConflict());
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json")
                .content(replacement.replace(command.toString(), UUID.randomUUID().toString())))
                .andExpect(status().isConflict());
        assertPosition(BUY_DAY, "0", null);
        assertPosition(newDay, "4", "52");
        assertPosition(sellDay, "2", "26");
        assertThat(ledger.cashTotals(owner, account.accountId(), oldCashDay)).doesNotContainKey("RUB");
        assertCash(newCashDay, "-50");
        assertCash(newFeeDay, "-52");
        assertCash(sellDay.plusDays(1), "-12");
        assertThat(ledger.cashTotals(owner, account.accountId(), sellDay.plusDays(1))).hasEntrySatisfying("USD",
                total -> assertThat(total).isEqualByComparingTo("100"));
        mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.originalVersionId").value(buy.toString()))
                .andExpect(jsonPath("$.revisions.length()").value(1))
                .andExpect(jsonPath("$.revisions[0].action").value("REPLACE"))
                .andExpect(jsonPath("$.revisions[0].versionId").value(command.toString()));
        assertThat(operations()).contains(buy, sell, deposit).hasSize(4);
        assertThat(jdbc.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", buy).query(BigDecimal.class).single()).isEqualByComparingTo("-30");
    }

    @Test
    void laterManualRevisionDoesNotReplayAnAlreadySupersededCommand() throws Exception {
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, bd("3"), bd("10"), "RUB", BUY_DAY,
                cash("-30", BUY_DAY), Optional.empty()));
        var saleDay = BUY_DAY.plusDays(2);
        var sale = ledger.recordSale(owner, account.accountId(), new Sale(instrument, bd("3"), bd("20"), "RUB", saleDay,
                cash("60", saleDay), Optional.empty()));
        var revised = UUID.randomUUID();
        var cancelled = UUID.randomUUID();
        var path = base() + "/operations/" + sale + "/revisions";
        var replace = """
                {"commandId":"%s","expectedVersion":"%s","action":"REPLACE","reason":"only one unit sold",
                 "trade":{"quantity":"1","unitPrice":"20","priceCurrency":"RUB","tradeDate":"%s",
                 "cash":{"amount":"20","currency":"RUB","date":"%s"}}}
                """.formatted(revised, sale, saleDay, saleDay);
        var cancel = """
                {"commandId":"%s","expectedVersion":"%s","action":"CANCEL","reason":"latest execution withdrawn"}
                """.formatted(cancelled, revised);
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json").content(replace)).andExpect(status().isOk());
        assertPosition(saleDay, "2", "20");
        assertCash(saleDay, "-10");
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json").content(cancel)).andExpect(status().isOk());
        mvc.perform(post(path).header("Authorization", bearer).contentType("application/json").content(replace))
                .andExpect(status().isOk()).andExpect(jsonPath("$.versionId").value(revised.toString()));
        assertPosition(saleDay, "3", "30");
        assertCash(saleDay, "-30");
        mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.revisions.length()").value(2))
                .andExpect(jsonPath("$.revisions[1].previousVersionId").value(revised.toString()))
                .andExpect(jsonPath("$.revisions[1].versionId").value(cancelled.toString()));
        assertThat(operations()).hasSize(3);
    }

    private java.util.List<UUID> operations() {
        return jdbc.sql("SELECT id FROM ledger_operation WHERE ledger_id = :id")
                .param("id", account.ledgerId()).query(UUID.class).list();
    }

    private void assertPosition(LocalDate asOf, String quantity, String basis) throws Exception {
        var result = mvc.perform(get(base() + "/positions/" + instrument).param("asOf", asOf.toString())
                .header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.quantity").value(quantity));
        if (basis == null) {
            result.andExpect(jsonPath("$.basis").doesNotExist());
        } else {
            result.andExpect(jsonPath("$.basis.totalCost.numerator").value(basis))
                    .andExpect(jsonPath("$.basis.totalCost.denominator").value("1"));
        }
    }

    private void assertCash(LocalDate day, String subtotal) throws Exception {
        assertThat(ledger.cashTotals(owner, account.accountId(), day)).hasEntrySatisfying("RUB",
                total -> assertThat(total).isEqualByComparingTo(subtotal));
    }

    private String base() {
        return "/api/ledger-accounts/" + account.accountId();
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private static Cash cash(String amount, LocalDate day) {
        return new Cash("RUB", bd(amount), day);
    }

    private static Fee fee(String amount, LocalDate day) {
        return new Fee(cash(amount, day), FeeTreatment.SEPARATE);
    }
}
