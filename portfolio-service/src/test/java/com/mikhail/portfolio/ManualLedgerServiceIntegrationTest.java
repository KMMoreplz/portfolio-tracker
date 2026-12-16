package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Environment;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Input;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Scope;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Buy;
import com.mikhail.portfolio.ledger.BrokerLedgerService.CashFact;
import com.mikhail.portfolio.ledger.BrokerLedgerService.CashKind;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Component;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Evidence;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Origin;
import com.mikhail.portfolio.ledger.BrokerLedgerService.OriginMode;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Status;
import com.mikhail.portfolio.ledger.LedgerEffectTime;
import com.mikhail.portfolio.ledger.LedgerEffectTime.Granularity;
import com.mikhail.portfolio.ledger.LedgerEffectTime.Role;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.AccruedInterest;
import com.mikhail.portfolio.ledger.ManualLedgerService.BondTrade;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.CurrencyExchange;
import com.mikhail.portfolio.ledger.ManualLedgerService.DividendTax;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Nominal;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import com.mikhail.portfolio.ledger.ManualLedgerService.StandaloneCashKind;
import com.mikhail.portfolio.ledger.ManualLedgerService.TaxTreatment;
import com.mikhail.portfolio.notification.PortfolioEventPublisher;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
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

    @Autowired private MockMvc mvc;
    @Autowired private BrokerLedgerService brokerLedger;
    @Autowired private BrokerLedgerObservationStore observations;
    @Autowired private JdbcClient jdbc;
    @Autowired private ManualLedgerService ledger;
    @MockitoBean private PortfolioEventPublisher publisher;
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
    void boundBrokerWithoutCoverageDoesNotProveZeroQuantity() throws Exception {
        var account = seedBoundBrokerAccount(new Scope("fixture", Environment.SANDBOX, "no-position-coverage"));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").doesNotExist())
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
    }

    @Test
    void explicitlyRecordedBrokerZeroAppliesOnlyToTheDateOfTheOpening() throws Exception {
        var account = seedBoundBrokerAccount(new Scope("fixture", Environment.SANDBOX, "confirmed-zero-opening"));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var historical = new ManualLedgerService.OpeningPosition(UUID.randomUUID(),TRADE_DAY,BigDecimal.ZERO,
                "dated statement confirms no holding",null,false,null);
        assertThat(ledger.recordOpeningPosition(owner,account.accountId(),instrument,historical)).isEqualTo(historical.commandId());
        assertThat(ledger.recordOpeningPosition(owner,account.accountId(),instrument,historical)).isEqualTo(historical.commandId());
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("0"))
                .andExpect(jsonPath("$.quantityStatus").value("ESTABLISHED"))
                .andExpect(jsonPath("$.basis").doesNotExist());
        mvc.perform(get(path).param("asOf", TRADE_DAY.plusDays(1).toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").doesNotExist())
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.confirmedQuantity").value("0"));
    }

    @Test
    void openingTotalDoesNotProveFeeBreakdown() throws Exception {
        var account = ledger.openManualAccount(owner);
        ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("6"), "statement shows total basis only",
                new ManualLedgerService.OpeningCost("RUB", amount("120")), false, null));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        mvc.perform(get(path).param("asOf", TRADE_DAY.minusDays(1).toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("6"))
                .andExpect(jsonPath("$.basis.acquisitionCost").doesNotExist())
                .andExpect(jsonPath("$.basis.knownCapitalizedPurchaseFee").doesNotExist())
                .andExpect(jsonPath("$.basis.capitalizedPurchaseFeeComplete").value(false))
                .andExpect(jsonPath("$.basis.totalCost.numerator").value("120"));
        var fee = new Fee(cash("RUB", "-2", CASH_DAY), FeeTreatment.SEPARATE);
        ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("2"), amount("20"), "RUB", TRADE_DAY,
                cash("RUB", "-40", CASH_DAY), Optional.of(fee)));
        ledger.recordSale(owner, account.accountId(), new Sale(instrument, amount("4"), amount("30"), "RUB", TRADE_DAY.plusDays(1),
                cash("RUB", "120", CASH_DAY), Optional.empty()));
        mvc.perform(get(path).param("asOf", TRADE_DAY.plusDays(1).toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("4"))
                .andExpect(jsonPath("$.basis.acquisitionCost").doesNotExist())
                .andExpect(jsonPath("$.basis.knownCapitalizedPurchaseFee.numerator").value("1"))
                .andExpect(jsonPath("$.basis.capitalizedPurchaseFeeComplete").value(false))
                .andExpect(jsonPath("$.basis.totalCost.numerator").value("81"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disputedFeePreservesExactlyTheIndependentPurchaseCost(boolean included) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "disputed-fee-" + included);
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXECUTION", "disputed-fee-execution");
        var raw = new OriginalPayment("RUB", "-120");
        var observation = evidenceObservation(account, scope, ref, Optional.of(raw));
        var fee = new Fee(cash("RUB", "-2", CASH_DAY), included ? FeeTreatment.INCLUDED_IN_CASH : FeeTreatment.SEPARATE);
        var operation = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), observation, "purchase and evidenced fee", List.of(ref)),
                new Buy(purchase(instrument, cash("RUB", "-120", CASH_DAY), Optional.of(fee))),
                List.of(new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observation, OriginMode.DERIVED, "lots", "lots-to-items:v1", "3"),
                        new Origin(Component.FEE, observation, OriginMode.DERIVED, "fee", "statement:v1", "2")));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var read = get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner));
        var reader = new tools.jackson.databind.ObjectMapper();
        var before = reader.readTree(mvc.perform(read).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        var beforeBasis = before.hasNonNull("confirmedBasis") ? before.path("confirmedBasis") : before.path("basis");
        assertThat(beforeBasis.path("acquisitionCost").path("numerator").asString()).isEqualTo(included ? "118" : "120");
        assertThat(beforeBasis.path("capitalizedPurchaseFeeComplete").asBoolean()).isTrue();
        var dispute = evidenceObservation(account, scope, ref, Optional.of(raw));
        brokerLedger.reviewComponentConflict(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), dispute, "Contradictory purchase fee", List.of(ref)), operation, Component.FEE);
        var after = reader.readTree(mvc.perform(read).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BASIS_CONFLICT")).andReturn().getResponse().getContentAsByteArray());
        var basis = after.path("confirmedBasis");
        if (included) {
            assertThat(basis.path("totalCost").path("numerator").asString()).isEqualTo("120");
            assertThat(basis.hasNonNull("acquisitionCost")).isFalse();
        } else {
            assertThat(basis.path("acquisitionCost").path("numerator").asString()).isEqualTo("120");
            assertThat(basis.hasNonNull("totalCost")).isFalse();
        }
        assertThat(basis.hasNonNull("knownCapitalizedPurchaseFee")).isFalse();
        assertThat(basis.path("capitalizedPurchaseFeeComplete").asBoolean()).isFalse();
        assertThat(after.path("confirmedQuantity").asString()).isEqualTo("3");
        assertThat(after.hasNonNull("quantity")).isFalse();
    }

    @Test
    void brokerPositionWritesAreDeniedButHistoricalReadbackIsKept() throws Exception {
        var account=seedBoundBrokerAccount(new Scope("fixture",Environment.SANDBOX,"broker-read-only"));
        var path="/api/ledger-accounts/"+account.accountId()+"/positions/"+instrument;
        var opening=UUID.randomUUID();
        var adjust=UUID.randomUUID();
        ledger.recordOpeningPosition(owner,account.accountId(),instrument,new ManualLedgerService.OpeningPosition(
                opening,TRADE_DAY,amount("6"),"historical opening",null,false,null));
        ledger.adjustPosition(owner,account.accountId(),instrument,new ManualLedgerService.PositionAdjustment(
                adjust,opening,amount("6"),amount("7"),"historical adjustment","historic proof"));
        var body="""
                {"commandId":"%s","operationId":"%s","expectedQuantity":"6","quantity":"7",
                 "reason":"historical adjustment","provenance":"historic proof"}
                """.formatted(adjust,opening);
        mvc.perform(post(path+"/adjustments").with(sessionFor(owner)).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(path+"/adjustments/"+adjust+"/cancel").with(sessionFor(owner)).contentType("application/json")
                .content("{\"commandId\":\""+UUID.randomUUID()+"\",\"reason\":\"manual\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(path+"/opening").with(sessionFor(owner)).contentType("application/json").content("""
                {"commandId":"%s","asOf":"%s","quantity":"6","provenance":"historical opening"}
                """.formatted(opening,TRADE_DAY))).andExpect(status().isForbidden());
        mvc.perform(get(path+"/events").with(sessionFor(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.opening.id").value(opening.toString()))
                .andExpect(jsonPath("$.adjustments[0].id").value(adjust.toString()))
                .andExpect(jsonPath("$.adjustments[0].cancellationId").doesNotExist());
    }

    @Test
    void newOpeningStillRequiresAnInstrumentWithoutPostedTrades() throws Exception {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-120", CASH_DAY), Optional.empty()));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        mvc.perform(post(path + "/opening").with(sessionFor(owner)).contentType("application/json").content("""
                {"commandId":"%s","asOf":"%s","quantity":"6","provenance":"earlier but not yet used to reconcile trades"}
                """.formatted(UUID.randomUUID(), TRADE_DAY.minusDays(1)))).andExpect(status().isBadRequest());
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("3"));
        assertThat(ledger.positionEvents(owner, account.accountId(), instrument).opening()).isNull();
    }

    @Test
    void openingPositionIsADatedHoldingWithKnownBasisNotACashFlow() throws Exception {
        var account = ledger.openManualAccount(owner);
        var day = TRADE_DAY.minusDays(2);
        var base = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        mvc.perform(post(base + "/opening")
                .with(sessionFor(owner)).contentType("application/json").content("""
                {"commandId":"%s","asOf":"%s","quantity":"6","provenance":"signed opening statement",
                 "cost":{"currency":"RUB","amount":"120"}}
                """.formatted(UUID.randomUUID(), day))).andExpect(status().isCreated());
        mvc.perform(get(base).param("asOf", day.minusDays(1).toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BEFORE_OPENING"))
                .andExpect(jsonPath("$.quantity").doesNotExist());
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
        ledger.recordSale(owner, account.accountId(), new Sale(instrument, new BigDecimal("2"), new BigDecimal("30"),
                "RUB", TRADE_DAY, new Cash("RUB", new BigDecimal("60"), CASH_DAY), Optional.empty()));
        var position = ledger.position(owner, account.accountId(), instrument);
        assertThat(position.quantity()).isEqualByComparingTo("4");
        assertThat(position.basis().orElseThrow().totalCost().orElseThrow().toDecimal(2)).isEqualByComparingTo("80");
        assertThat(ledger.cashTotals(owner, account.accountId()).get("RUB")).isEqualByComparingTo("60");
    }

    @Test
    void positionCorrectionIsAnAuditedOverlayAndCancellationDoesNotReviveOnReplay() throws Exception {
        var account = ledger.openManualAccount(owner);
        var purchase = ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, new BigDecimal("6"),
                new BigDecimal("20"), "RUB", TRADE_DAY, new Cash("RUB", new BigDecimal("-120"), CASH_DAY), Optional.empty()));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var correction = UUID.randomUUID();
        var data = """
                {"commandId":"%s","operationId":"%s","expectedQuantity":"6","quantity":"8",
                 "reason":"two units omitted","provenance":"owner confirms original execution"}
                """.formatted(correction, purchase);
        var other = newOwner();
        mvc.perform(post(path + "/adjustments")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                        .contentType("application/json").content(data))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/adjustments").with(sessionFor(other))
                .contentType("application/json").content(data)).andExpect(status().isNotFound());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path + "/adjustments").with(sessionFor(owner))
                    .contentType("application/json").content(data)).andExpect(status().isCreated());
        }
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("8"))
                .andExpect(jsonPath("$.status").value("MANUAL_ADJUSTMENT"))
                .andExpect(jsonPath("$.basis").doesNotExist());
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", purchase).query(BigDecimal.class).single()).isEqualByComparingTo("6");
        assertThat(ledger.cashTotals(owner, account.accountId()).get("RUB")).isEqualByComparingTo("-120");
        var cancel = """
                {"commandId":"%s","reason":"statement clarified the number of units"}
                """.formatted(UUID.randomUUID());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path + "/adjustments/" + correction + "/cancel").with(sessionFor(owner))
                    .contentType("application/json").content(cancel)).andExpect(status().isCreated());
        }
        mvc.perform(post(path + "/adjustments").with(sessionFor(owner))
                .contentType("application/json").content(data)).andExpect(status().isCreated());
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value("6"));
        mvc.perform(get(path + "/events").with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.adjustments[0].id").value(correction.toString()))
                .andExpect(jsonPath("$.adjustments[0].cancellationId").exists());
    }

    @Test
    void openingWithoutCostIsNotZeroCostAndCannotOverlapHistory() throws Exception {
        var account = ledger.openManualAccount(owner);
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var json = """
                {"commandId":"%s","asOf":"%s","quantity":"3","provenance":"opening statement"}
                """.formatted(UUID.randomUUID(), TRADE_DAY);
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path + "/opening").with(sessionFor(owner))
                    .contentType("application/json").content(json)).andExpect(status().isCreated());
        }
        mvc.perform(post(path + "/opening").with(sessionFor(owner))
                .contentType("application/json").content(json.replace("3\"", "4\""))).andExpect(status().isBadRequest());
        assertThat(ledger.position(owner, account.accountId(), instrument).basis()).isEmpty();
        assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, BigDecimal.ONE,
                BigDecimal.TEN, "RUB", TRADE_DAY, new Cash("RUB", BigDecimal.TEN.negate(), CASH_DAY), Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("opening date");
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Test
    void brokerPositionAdjustmentSurvivesRelinkingButDoesNotMaskProvenConflict() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "position-adjustments");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXECUTION", "before-rename");
        var raw = new OriginalPayment("RUB", "-120");
        var observation = evidenceObservation(account, scope, ref, Optional.of(raw));
        var purchase = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), observation, "Independent booking", List.of(ref)),
                new Buy(purchase(instrument, cash("RUB", "-120", CASH_DAY), Optional.empty())),
                List.of(new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observation, OriginMode.DERIVED, "lots", "lots-to-items:v1", "3")));
        var otherInstrument = jdbc.sql("INSERT INTO securities(ticker, name, currency) VALUES (:ticker, 'Independent', 'RUB') RETURNING id")
                .param("ticker", "LI" + owner).query(Long.class).single();
        ledger.recordOpeningPosition(owner, account.accountId(), otherInstrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY, amount("2"), "separate opening evidence", null, false, null));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var command = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), purchase, amount("3"), amount("4"),
                "quantity discrepancy", "local supporting document");
        ledger.adjustPosition(owner, account.accountId(), instrument, command);
        var renamed = new ExternalRef("EXECUTION", "after-rename");
        var repeat = evidenceObservation(account, scope, renamed, Optional.of(raw));
        brokerLedger.review(owner, account.accountId(), new Evidence(UUID.randomUUID(), repeat, "Same execution", List.of(renamed)),
                Status.CONFIRMED, purchase);
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("4");
        var dispute = evidenceObservation(account, scope, renamed, Optional.of(raw));
        brokerLedger.reviewComponentConflict(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), dispute, "Contradictory execution quantity independently established", List.of(renamed)),
                purchase, Component.INSTRUMENT);
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.quantity").doesNotExist());
        assertThat(ledger.position(owner, account.accountId(), otherInstrument).quantity()).isEqualByComparingTo("2");
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo("-120");
        assertThat(ledger.adjustPosition(owner, account.accountId(), instrument, command)).isEqualTo(command.commandId());
        ledger.cancelPositionAdjustment(owner, account.accountId(), instrument, command.commandId(),
                new ManualLedgerService.PositionCancellation(UUID.randomUUID(), "withdraw local claim"));
        assertThat(ledger.positionSnapshot(owner, account.accountId(), instrument, TRADE_DAY).status()).isEqualTo("CONFLICT");
        assertThat(ledger.positionEvents(owner, account.accountId(), instrument).adjustments()).singleElement()
                .satisfies(a -> assertThat(a.cancellationId()).isNotNull());
        var rawPath = "/api/ledger-accounts/" + account.accountId() + "/observations/" + observation;
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                    org.springframework.http.HttpMethod.valueOf(method), rawPath).with(sessionFor(owner))
                    .contentType("application/json").content("{}"))
                    .andExpect(status().isMethodNotAllowed());
        }
        assertThat(observations.find(owner, account.accountId(), observation).orElseThrow().input().payment()).contains(raw);
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", purchase).query(BigDecimal.class).single()).isEqualByComparingTo("3");
    }

    @Test
    void bondOpeningStartsBothQuantityViewsWithoutInventingNominalOrCash() {
        var account = ledger.openManualAccount(owner);
        var day = TRADE_DAY.minusDays(1);
        ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), day, amount("6"), "dated bond holdings", null, true, null));
        var initial = ledger.bondPosition(owner, account.accountId(), instrument, day);
        assertThat(initial.quantity()).isEqualByComparingTo("6");
        assertThat(initial.settledQuantity()).isEqualByComparingTo("6");
        assertThat(initial.nominal()).isEmpty();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
        ledger.recordBondTrade(owner, account.accountId(), new BondTrade(false, instrument, amount("2"),
                new Nominal("RUB", amount("100")), TRADE_DAY, TRADE_DAY.plusDays(1),
                cash("RUB", "200", CASH_DAY), Optional.empty(), Optional.empty()));
        assertThat(ledger.bondPosition(owner, account.accountId(), instrument, TRADE_DAY).settledQuantity()).isEqualByComparingTo("6");
        assertThat(ledger.bondPosition(owner, account.accountId(), instrument, CASH_DAY).settledQuantity()).isEqualByComparingTo("4");
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("4");
    }

    @Test
    void positionAdjustmentNeedsCurrentExactTargetAndCannotStackOrOversell() {
        var account = ledger.openManualAccount(owner);
        var purchase = ledger.recordPurchase(owner, account.accountId(), new Purchase(instrument, amount("6"),
                amount("20"), "RUB", TRADE_DAY, cash("RUB", "-120", CASH_DAY), Optional.empty()));
        ledger.recordSale(owner, account.accountId(), new Sale(instrument, amount("4"), amount("25"), "RUB",
                TRADE_DAY.plusDays(1), cash("RUB", "100", CASH_DAY), Optional.empty()));
        var other = ledger.openManualAccount(owner);
        var command = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), purchase, amount("6"), amount("3"), "test", "proof");
        assertThatThrownBy(() -> ledger.adjustPosition(owner, other.accountId(), instrument, command))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ledger.adjustPosition(owner, account.accountId(), instrument, command))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("inconsistent");
        var stale = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), purchase, amount("7"), amount("8"), "test", "proof");
        assertThatThrownBy(() -> ledger.adjustPosition(owner, account.accountId(), instrument, stale))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("does not match");
        assertThat(ledger.positionEvents(owner, account.accountId(), instrument).adjustments()).isEmpty();
        var valid = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), purchase, amount("6"), amount("7"), "test", "proof");
        ledger.adjustPosition(owner, account.accountId(), instrument, valid);
        var stack = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), purchase, amount("6"), amount("8"), "test", "proof");
        assertThatThrownBy(() -> ledger.adjustPosition(owner, account.accountId(), instrument, stack))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("active");
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("3");
    }

    @Test
    void disputedPurchaseCashDoesNotHideKnownQuantityOrAssertItsBasis() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "position-basis-conflict");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXECUTION", "conflicted-payment");
        var raw = new OriginalPayment("RUB", "-120");
        var observation = evidenceObservation(account, scope, ref, Optional.of(raw));
        var operation = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), observation, "Independent booking", List.of(ref)),
                new Buy(purchase(instrument, cash("RUB", "-120", CASH_DAY), Optional.empty())),
                List.of(new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observation, OriginMode.DERIVED, "lots", "lots-to-items:v1", "3")));
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedBasis.currency").value("RUB"))
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.quantity").doesNotExist());
        var dispute = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-130")));
        brokerLedger.reviewComponentConflict(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), dispute, "Contradictory purchase settlement", List.of(ref)), operation, Component.CASH);
        mvc.perform(get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BASIS_CONFLICT"))
                .andExpect(jsonPath("$.confirmedQuantity").value("3"))
                .andExpect(jsonPath("$.confirmedBasis").doesNotExist()).andExpect(jsonPath("$.quantity").doesNotExist());
    }

    @Test
    void cancellationPersistsEvenWhenCurrentTradesNoLongerReconcile() throws Exception {
        var account = ledger.openManualAccount(owner);
        var opening = ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("2"), "first dated count", null, false, null));
        var adjusted = ledger.adjustPosition(owner, account.accountId(), instrument, new ManualLedgerService.PositionAdjustment(
                UUID.randomUUID(), opening, amount("2"), amount("4"), "received second count", "revised count"));
        ledger.recordSale(owner, account.accountId(), new Sale(instrument, amount("3"), amount("25"), "RUB", TRADE_DAY,
                cash("RUB", "75", CASH_DAY), Optional.empty()));
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("1");
        ledger.cancelPositionAdjustment(owner, account.accountId(), instrument, adjusted,
                new ManualLedgerService.PositionCancellation(UUID.randomUUID(), "second count retracted"));
        assertThat(ledger.positionSnapshot(owner, account.accountId(), instrument, TRADE_DAY).status()).isEqualTo("CONFLICT");
        assertThat(ledger.positionSnapshot(owner, account.accountId(), instrument, TRADE_DAY.minusDays(1)).position().quantity())
                .isEqualByComparingTo("2");
        assertThat(ledger.cashTotals(owner, account.accountId()).get("RUB")).isEqualByComparingTo("75");
    }

    @ParameterizedTest
    @ValueSource(ints = {TransactionDefinition.ISOLATION_READ_COMMITTED, TransactionDefinition.ISOLATION_REPEATABLE_READ})
    void simultaneousAdjustmentsCannotBothApplyToTheSameFact(int isolation) throws Exception {
        var account = ledger.openManualAccount(owner);
        var opening = ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY, amount("4"), "statement", null, false, null));
        var bothReady = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> tryPositionAdjustment(account.accountId(), opening, "5", isolation, bothReady));
            var second = executor.submit(() -> tryPositionAdjustment(account.accountId(), opening, "6", isolation, bothReady));
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        var events = ledger.positionEvents(owner, account.accountId(), instrument).adjustments();
        assertThat(events).hasSize(1);
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity())
                .isEqualByComparingTo(events.getFirst().quantity());
    }

    private boolean tryPositionAdjustment(UUID account, UUID opening, String replacement, int isolation, CountDownLatch ready) {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(isolation);
        try {
            return Boolean.TRUE.equals(transaction.execute(status -> {
                // Before entering the write guard, both outer transactions must have read the original history.
                assertThat(jdbc.sql("SELECT count(*) FROM ledger_position_adjustment WHERE target_id = :target")
                        .param("target", opening).query(Long.class).single()).isZero();
                ready.countDown();
                try {
                    assertThat(ready.await(8, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
                ledger.adjustPosition(owner, account, instrument, new ManualLedgerService.PositionAdjustment(
                        UUID.randomUUID(), opening, amount("4"), amount(replacement), "manual recount", "fixture"));
                return true;
            }));
        } catch (ConcurrencyFailureException ex) {
            if (isolation != TransactionDefinition.ISOLATION_REPEATABLE_READ) throw ex;
            return false;
        } catch (IllegalArgumentException ex) {
            assertThat(ex).hasMessageContaining("active adjustment");
            return false;
        }
    }

    @Test
    void brokerEvidencePreservesRawBytesOriginalDigitsAndTypedReferencesWithoutAPosting() {
        var scope = new Scope("fixture", Environment.SANDBOX, "account-01");
        var brokerAccount = seedBoundBrokerAccount(scope);
        var raw = new byte[]{(byte) 0xf1, 0, 0x11};
        var rawTimestamp = "2026-11-23T00:30:00.123456789+03:00";
        var original = new OriginalPayment("RUB", "-9007199254740993.123456789");
        var refs = java.util.Set.of(new ExternalRef("ORDER", "009"), new ExternalRef("EXECUTION", "009"));
        var evidence = new Input("fixture-operations", "range=fixture-1", "EXTERNAL_UNKNOWN", rawTimestamp,
                "fixture-binary", raw, Optional.of(original), refs);
        var first = observations.append(owner, brokerAccount.accountId(), scope, evidence);
        var next = observations.append(owner, brokerAccount.accountId(), scope, new Input("fixture-operations", "range=fixture-1",
                null, null, "fixture-binary", new byte[]{0x22}, Optional.empty(), refs));

        assertThat(first).isNotEqualTo(next);
        var stored = observations.find(owner, brokerAccount.accountId(), first).orElseThrow();
        assertThat(stored.scope()).isEqualTo(scope);
        assertThat(stored.receivedAt()).isNotNull();
        assertThat(stored.input().payload()).containsExactly(raw);
        assertThat(stored.input().requestContext()).isEqualTo("range=fixture-1");
        assertThat(stored.input().sourceStatus()).isEqualTo("EXTERNAL_UNKNOWN");
        assertThat(stored.input().sourceTimeText()).isEqualTo(rawTimestamp);
        assertThat(stored.input().payment()).contains(original);
        assertThat(stored.input().refs()).containsExactlyInAnyOrderElementsOf(refs);
        var other = observations.find(owner, brokerAccount.accountId(), next).orElseThrow().input();
        assertThat(other.payment()).isEmpty();
        assertThat(other.sourceStatus()).isNull();
        assertThat(other.sourceTimeText()).isNull();
        assertThat(other.payload()).containsExactly((byte) 0x22);
        assertThat(operationCount(brokerAccount.ledgerId())).isZero();
    }

    @Test
    void brokerEvidenceCannotCrossOwnerAccountOrEnvironment() {
        var scope = new Scope("fixture", Environment.SANDBOX, "account-01");
        var brokerAccount = seedBoundBrokerAccount(scope);
        var input = new Input("fixture-operations", "range=fixture-1", null, null, "fixture-binary", new byte[]{1},
                Optional.empty(), java.util.Set.of());
        var foreignOwner = newOwner();
        var otherAccount = ledger.openManualAccount(owner).accountId();
        assertThatThrownBy(() -> observations.append(foreignOwner, brokerAccount.accountId(), scope, input))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> observations.append(owner, otherAccount, scope, input))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> observations.append(owner, brokerAccount.accountId(),
                new Scope("fixture", Environment.PRODUCTION, scope.externalAccountRef()), input))
                .isInstanceOf(NoSuchElementException.class);
        var id = observations.append(owner, brokerAccount.accountId(), scope, input);
        assertThat(observations.find(foreignOwner, brokerAccount.accountId(), id)).isEmpty();
        assertThat(observations.find(owner, otherAccount, id)).isEmpty();
        assertThat(observations.find(owner, brokerAccount.accountId(), id)).isPresent();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_broker_observation WHERE ledger_id = :ledger")
                .param("ledger", brokerAccount.ledgerId()).query(Long.class).single()).isOne();
    }

    @Test
    void confirmedBrokerFactHasExactCashSeparateFromObservationAndStableEvidence() {
        var scope = new Scope("fixture", Environment.SANDBOX, "canonical-account");
        var account = seedBoundBrokerAccount(scope);
        var originalRef = new ExternalRef("EXECUTION", "before-rename");
        var newRef = new ExternalRef("EXECUTION", "after-rename");
        var raw = new OriginalPayment("RUB", "-60.130000001");
        var observed = evidenceObservation(account, scope, originalRef, Optional.of(raw));
        var confirmation = new Evidence(UUID.randomUUID(), observed, "Independent booking evidence establishes payment role", List.of(originalRef));
        var purchase = new Buy(purchase(instrument, cash("RUB", raw.amountText(), CASH_DAY), Optional.empty()));
        var origins = List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null),
                new Origin(Component.INSTRUMENT, observed, OriginMode.DERIVED, "lots", "lots-to-items:v1", "lots=1;lotSize=3"));
        var operation = brokerLedger.confirm(owner, account.accountId(), confirmation, purchase, origins);
        assertThat(brokerLedger.confirm(owner, account.accountId(), confirmation, purchase, origins.reversed())).isEqualTo(operation);
        assertThatThrownBy(() -> brokerLedger.confirm(owner, account.accountId(), confirmation,
                new Buy(purchase(instrument, cash("RUB", "-60", CASH_DAY), Optional.empty())), origins))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Local decision ID");
        var subsequentlyObserved = evidenceObservation(account, scope, newRef, Optional.of(raw));
        var reassociation = new Evidence(UUID.randomUUID(), subsequentlyObserved, "Same execution independently established after ID change", List.of(newRef));
        assertThat(brokerLedger.review(owner, account.accountId(), reassociation, Status.CONFIRMED, operation))
                .isEqualTo(reassociation.decisionId());
        assertThat(brokerLedger.review(owner, account.accountId(), reassociation, Status.CONFIRMED, operation))
                .isEqualTo(reassociation.decisionId());
        var readback = brokerLedger.operationEvidence(owner, account.accountId(), operation).orElseThrow();
        assertThat(readback.source()).isEqualTo("BROKER");
        assertThat(readback.kind()).isEqualTo("BUY");
        assertThat(readback.status()).isEqualTo("CONFIRMED");
        assertThat(readback.origins()).containsExactlyInAnyOrderElementsOf(origins);
        assertThat(readback.decisions()).extracting(review -> review.evidence()).containsExactlyInAnyOrder(confirmation, reassociation);
        assertThat(observations.find(owner, account.accountId(), observed).orElseThrow().input().payment()).contains(raw);
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY.minusDays(1))).isEmpty();
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo(raw.amountText());
        assertThat(operationCount(account.ledgerId())).isOne();
    }

    @Test
    void confirmedBrokerBondPrincipalAndFxKeepIndependentDatedComponents() {
        var scope = new Scope("fixture", Environment.SANDBOX, "principal-and-fx");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("BROKER_FACT", "fixture-related-facts");
        var observed = evidenceObservation(account, scope, ref, Optional.empty());
        var nominal = new Nominal("RUB", amount("100"));
        brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Executed bond purchase", List.of(ref)),
                new BrokerLedgerService.Bond(new BondTrade(true, instrument, amount("2"), nominal, TRADE_DAY,
                        TRADE_DAY.plusDays(1), cash("RUB", "-200", CASH_DAY), Optional.empty(), Optional.empty())),
                List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "purchase.booking", null, null),
                        new Origin(Component.BOND_EVENT, observed, OriginMode.OBSERVED, "purchase.delivery", null, null)));
        var day = CASH_DAY.plusDays(3);
        var effect = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Confirmed amortization", List.of(ref)),
                new BrokerLedgerService.Amortization(instrument, day, nominal, new Nominal("RUB", amount("80"))),
                List.of(new Origin(Component.BOND_EVENT, observed, OriginMode.OBSERVED, "principal.nominal", null, null)));
        var receipt = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Confirmed booked principal", List.of(ref)),
                new CashFact(CashKind.BOND_PRINCIPAL_CREDIT, cash("RUB", "40", day.plusDays(1))),
                List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "principal.booking", null, null)));
        var association = new Evidence(UUID.randomUUID(), observed, "Confirmed relation of receipt to amortization", List.of(ref));
        brokerLedger.linkPrincipalReceipt(owner, account.accountId(), association, effect, receipt);
        brokerLedger.linkPrincipalReceipt(owner, account.accountId(), association, effect, receipt);
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), day).get("RUB")).isEqualByComparingTo("-200");
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), day.plusDays(1)).get("RUB")).isEqualByComparingTo("-160");

        brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Both native FX bookings", List.of(ref)),
                new BrokerLedgerService.Exchange(new CurrencyExchange(cash("RUB", "-90", day.plusDays(2)),
                        cash("USD", "1.000000001", day.plusDays(4)), Optional.empty())),
                List.of(new Origin(Component.FX_DEBIT, observed, OriginMode.OBSERVED, "exchange.debit", null, null),
                        new Origin(Component.FX_CREDIT, observed, OriginMode.OBSERVED, "exchange.credit", null, null)));
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), day.plusDays(2))).doesNotContainKey("USD");
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), day.plusDays(4)).get("USD")).isEqualByComparingTo("1.000000001");
        assertThat(operationCount(account.ledgerId())).isEqualTo(4);
        assertThat(jdbc.sql("SELECT cash_operation_id FROM ledger_bond_principal_cash WHERE effect_id = :id")
                .param("id", effect).query(UUID.class).single()).isEqualTo(receipt);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARTIAL", "CONFLICT", "UNSUPPORTED"})
    void unresolvedBrokerObservationDoesNotBecomeCash(String status) {
        var scope = new Scope("fixture", Environment.SANDBOX, "unresolved-account");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("ORDER", "not-an-execution");
        var observed = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-99")));
        var assessment = new Evidence(UUID.randomUUID(), observed, "No independent booking evidence", List.of(ref));
        var id = brokerLedger.review(owner, account.accountId(), assessment, Status.valueOf(status), null);
        var review = brokerLedger.reviewDetails(owner, account.accountId(), id).orElseThrow();
        assertThat(review.status().name()).isEqualTo(status);
        assertThat(review.evidence()).isEqualTo(assessment);
        assertThat(review.operationId()).isNull();
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY)).isEmpty();
        assertThat(operationCount(account.ledgerId())).isZero();
    }

    @Test
    void brokerDecisionRollbackKeepsRawEvidenceButPostsNothingWithoutMatchingProvenance() {
        var scope = new Scope("fixture", Environment.SANDBOX, "rollback-account");
        var account = seedBoundBrokerAccount(scope);
        var other = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "deposit-ref");
        var raw = new OriginalPayment("RUB", "100");
        var observed = evidenceObservation(account, scope, ref, Optional.of(raw));
        var unrelated = evidenceObservation(other, scope, ref, Optional.of(raw));
        var decision = new Evidence(UUID.randomUUID(), observed, "Booking evidence", List.of(ref));
        var fact = new CashFact(CashKind.DEPOSIT, cash("RUB", "100", CASH_DAY));
        assertThatThrownBy(() -> brokerLedger.confirm(owner, account.accountId(), decision, fact, List.of(
                new Origin(Component.CASH, unrelated, OriginMode.OBSERVED, "payment", null, null))))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> brokerLedger.confirm(owner, account.accountId(), decision, fact, List.of()))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class,
                        error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class,
                                sql -> assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_operation_requires_evidence")));
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), decision.decisionId())).isEmpty();
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY)).isEmpty();
        assertThat(observations.find(owner, account.accountId(), observed)).isPresent();
        assertThat(operationCount(account.ledgerId())).isZero();
    }

    @Test
    void evidenceHttpReadUsesSessionOwnerAndExactStringsWithoutReturningRawPayload() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "http-account");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "deposit-ref");
        var observed = evidenceObservation(account, scope, ref,
                Optional.of(new OriginalPayment("RUB", "9007199254740993.123456789")));
        var assessment = new Evidence(UUID.randomUUID(), observed, "Booking evidence", List.of(ref));
        var operation = brokerLedger.confirm(owner, account.accountId(), assessment,
                new CashFact(CashKind.DEPOSIT, cash("RUB", "9007199254740993.123456789", CASH_DAY)),
                List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null)));
        String base = "/api/ledger-accounts/" + account.accountId();
        var browser = sessionFor(owner);
        mvc.perform(get(base + "/operations/" + operation + "/evidence").with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value(operation.toString()))
                .andExpect(jsonPath("$.source").value("BROKER"))
                .andExpect(jsonPath("$.origins[0].observationId").value(observed.toString()))
                .andExpect(jsonPath("$.decisions[0].evidence.links[0].value").value("deposit-ref"));
        mvc.perform(get(base + "/observations/" + observed).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.originalPayment.amountText").value("9007199254740993.123456789"))
                .andExpect(jsonPath("$.sourceTimeText").value("2026-11-23T00:30:00.123456789+03:00"))
                .andExpect(jsonPath("$.payload").doesNotExist());
        mvc.perform(get(base + "/operations/" + operation + "/evidence").with(sessionFor(newOwner())))
                .andExpect(status().isNotFound());
        mvc.perform(get(base + "/observations/" + observed).with(sessionFor(newOwner())))
                .andExpect(status().isNotFound());
        mvc.perform(get(base + "/observations/" + observed).with(TestBrowserSession.seeded(owner, "wrong@example.invalid")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(base + "/decisions/" + assessment.decisionId()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
        mvc.perform(get(base + "/observations/" + observed)).andExpect(status().isUnauthorized());
    }

    private TestBrowserSession sessionFor(long user) {
        var email = jdbc.sql("SELECT email FROM users WHERE id = :id").param("id", user).query(String.class).single();
        return TestBrowserSession.seeded(user, email);
    }

    @Test
    void separatelyAppendedBrokerComponentCannotBypassProvenance() {
        var scope = new Scope("fixture", Environment.SANDBOX, "guard-account");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXECUTION", "purchase");
        var observed = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-100")));
        var confirmation = new Evidence(UUID.randomUUID(), observed, "Booking evidence", List.of(ref));
        var operation = brokerLedger.confirm(owner, account.accountId(), confirmation,
                new Buy(purchase(instrument, cash("RUB", "-100", CASH_DAY), Optional.empty())),
                List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observed, OriginMode.OBSERVED, "quantity", null, null)));
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                    VALUES (:op, 'RUB', -1, :day, 'SEPARATE')
                    """).param("op", operation).param("day", CASH_DAY).update();
            // Explicit checkpoint preserves rollback even on the older schema where the invariant is missing.
            jdbc.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            status.setRollbackOnly();
        })).isInstanceOfSatisfying(DataIntegrityViolationException.class,
                error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class,
                        sql -> assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_operation_requires_evidence")));
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo("-100");
    }

    @Test
    void differentDecisionIdDoesNotBookTheSameObservedPaymentAgain() {
        var scope = new Scope("fixture", Environment.SANDBOX, "stable-occurrence");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "deposit-one");
        var payment = Optional.of(new OriginalPayment("RUB", "100"));
        var observed = evidenceObservation(account, scope, ref, payment);
        var origin = new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null);
        var deposit = new CashFact(CashKind.DEPOSIT, cash("RUB", "100", CASH_DAY));
        var first = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), observed, "One independently confirmed occurrence", List.of(ref)), deposit, List.of(origin));
        var repeat = new Evidence(UUID.randomUUID(), observed, "Same occurrence during another review", List.of(ref));
        assertThat(brokerLedger.confirm(owner, account.accountId(), repeat, deposit, List.of(origin))).isEqualTo(first);
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), repeat.decisionId()).orElseThrow().operationId()).isEqualTo(first);
        assertThat(operationCount(account.ledgerId())).isOne();
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo("100");
        var contradictory = new Evidence(UUID.randomUUID(), observed, "Same payment with a different assumed cash date", List.of(ref));
        assertThatThrownBy(() -> brokerLedger.confirm(owner, account.accountId(), contradictory,
                new CashFact(CashKind.DEPOSIT, cash("RUB", "100", CASH_DAY.plusDays(1))), List.of(origin)))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class,
                        error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class,
                                sql -> assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_observed_component_once")));
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), contradictory.decisionId())).isEmpty();
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY.plusDays(1)).get("RUB")).isEqualByComparingTo("100");

        var otherRef = new ExternalRef("CASH_MOVEMENT", "deposit-two");
        var other = evidenceObservation(account, scope, otherRef, payment);
        var independent = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), other, "A separately confirmed second deposit", List.of(otherRef)), deposit,
                List.of(new Origin(Component.CASH, other, OriginMode.OBSERVED, "payment", null, null)));
        assertThat(independent).isNotEqualTo(first);
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo("200");
    }

    @Test
    void brokerCashConflictIsExposedWithoutDiscardingUnrelatedCash() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "conflicted-payment");
        var account = seedBoundBrokerAccount(scope);
        var disputed = confirmObservedDeposit(account, scope, "parent", "RUB", "100", CASH_DAY);
        confirmObservedDeposit(account, scope, "independent-rub", "RUB", "30", CASH_DAY.minusDays(1));
        confirmObservedDeposit(account, scope, "independent-usd", "USD", "10", CASH_DAY.minusDays(1));
        var forkA = new ExternalRef("REVISION", "branch-a");
        var forkB = new ExternalRef("REVISION", "branch-b");
        brokerLedger.review(owner, account.accountId(), new Evidence(UUID.randomUUID(),
                evidenceObservation(account, scope, forkA, Optional.of(new OriginalPayment("RUB", "110"))),
                "Both branches supersede the same confirmed payment and cannot be ordered", List.of(forkA)), Status.CONFLICT, disputed);
        brokerLedger.review(owner, account.accountId(), new Evidence(UUID.randomUUID(),
                evidenceObservation(account, scope, forkB, Optional.of(new OriginalPayment("RUB", "120"))),
                "Both branches supersede the same confirmed payment and cannot be ordered", List.of(forkB)), Status.CONFLICT, disputed);

        assertThat(brokerLedger.operationEvidence(owner, account.accountId(), disputed).orElseThrow().status()).isEqualTo("CONFLICT");
        assertThatThrownBy(() -> brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("conflict");
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY.minusDays(1)).get("RUB")).isEqualByComparingTo("30");
        String url = "/api/ledger-accounts/" + account.accountId() + "/cash";
        mvc.perform(get(url).param("asOf", CASH_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.currencies.RUB.status").value("CONFLICT"))
                .andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").value("30"))
                .andExpect(jsonPath("$.currencies.RUB.confirmedTotal").doesNotExist())
                .andExpect(jsonPath("$.currencies.USD.confirmedTotal").value("10"));
        mvc.perform(get(url).param("asOf", CASH_DAY.toString()).with(sessionFor(newOwner())))
                .andExpect(status().isNotFound());
        assertThat(jdbc.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", disputed).query(BigDecimal.class).single()).isEqualByComparingTo("100");
    }

    @ParameterizedTest
    @ValueSource(strings = {"WRONG_AMOUNT", "WRONG_CURRENCY", "MISSING_VALUE"})
    void typedObservedPaymentCannotBeBookedWithDifferentAmountCurrencyOrAbsentSource(String scenario) {
        var scope = new Scope("fixture", Environment.SANDBOX, "payment-check");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "deposit");
        var observed = evidenceObservation(account, scope, ref, scenario.equals("MISSING_VALUE") ? Optional.empty()
                : Optional.of(new OriginalPayment("RUB", "100.00")));
        var evidence = new Evidence(UUID.randomUUID(), observed, "Direct source copy", List.of(ref));
        var origin = new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null);
        var cash = cash(scenario.equals("WRONG_CURRENCY") ? "USD" : "RUB", scenario.equals("WRONG_AMOUNT") ? "101" : "100", CASH_DAY);
        assertThatThrownBy(() -> brokerLedger.confirm(owner, account.accountId(), evidence, new CashFact(CashKind.DEPOSIT, cash), List.of(origin)))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class,
                        error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class,
                                sql -> assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_observed_payment_matches_fact")));
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), evidence.decisionId())).isEmpty();
        assertThat(observations.find(owner, account.accountId(), observed)).isPresent();
    }

    @Test
    void conflictOnOneExchangeLegDoesNotEraseConfirmedOtherLeg() {
        var scope = new Scope("fixture", Environment.SANDBOX, "fx-conflict");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXCHANGE", "fx-1");
        var observed = evidenceObservation(account, scope, ref, Optional.empty());
        var op = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Both bookings", List.of(ref)),
                new BrokerLedgerService.Exchange(new CurrencyExchange(cash("RUB", "-100", CASH_DAY),
                        cash("USD", "1", CASH_DAY.plusDays(2)), Optional.empty())), List.of(
                        new Origin(Component.FX_DEBIT, observed, OriginMode.OBSERVED, "debit.booking", null, null),
                        new Origin(Component.FX_CREDIT, observed, OriginMode.OBSERVED, "credit.booking", null, null)));
        var fork = new ExternalRef("REVISION", "fx-credit-conflict");
        var revision = evidenceObservation(account, scope, fork, Optional.empty());
        var evidence = new Evidence(UUID.randomUUID(), revision, "Proof concerns the credit only", List.of(fork));
        assertThatThrownBy(() -> brokerLedger.review(owner, account.accountId(), evidence, Status.CONFLICT, op))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("explicit target");
        brokerLedger.reviewComponentConflict(owner, account.accountId(), evidence, op, Component.FX_CREDIT);
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), evidence.decisionId()).orElseThrow().conflictingComponent())
                .isEqualTo(Component.FX_CREDIT);
        assertThat(brokerLedger.cashSnapshot(owner, account.accountId(), CASH_DAY).status())
                .isEqualTo(BrokerLedgerService.CashStatus.CONFIRMED_FACTS_ONLY);
        var snapshot = brokerLedger.cashSnapshot(owner, account.accountId(), CASH_DAY.plusDays(2));
        assertThat(snapshot.status()).isEqualTo(BrokerLedgerService.CashStatus.CONFLICT);
        assertThat(snapshot.currencies().get("RUB").confirmedTotal()).isEqualTo("-100");
        assertThat(snapshot.currencies().get("USD").confirmedSubtotal()).isNull();
        assertThat(snapshot.currencies().get("USD").confirmedTotal()).isNull();
    }

    @Test
    void explicitlyDerivedPaymentDoesNotOverwriteTheOriginalAmount() {
        var scope = new Scope("fixture", Environment.SANDBOX, "derived-payment");
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "derived");
        var original = new OriginalPayment("RUB", "99.00");
        var observed = evidenceObservation(account, scope, ref, Optional.of(original));
        var evidence = new Evidence(UUID.randomUUID(), observed, "Fixture: separately proven result", List.of(ref));
        var origin = new Origin(Component.CASH, observed, OriginMode.DERIVED, "payment", "reconcile:v1",
                "payment:99.00 RUB; independently confirmed adjustment:1 RUB");
        var op = brokerLedger.confirm(owner, account.accountId(), evidence,
                new CashFact(CashKind.DEPOSIT, cash("RUB", "100", CASH_DAY)), List.of(origin));
        assertThat(brokerLedger.operationEvidence(owner, account.accountId(), op).orElseThrow().origins()).containsExactly(origin);
        assertThat(observations.find(owner, account.accountId(), observed).orElseThrow().input().payment()).contains(original);
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY).get("RUB")).isEqualByComparingTo("100");
    }

    private UUID confirmObservedDeposit(ManualLedgerService.Account account, Scope scope, String id, String currency, String value, LocalDate day) {
        var ref = new ExternalRef("CASH_MOVEMENT", id);
        var observation = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment(currency, value)));
        return brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observation, "Independent booking", List.of(ref)),
                new CashFact(CashKind.DEPOSIT, cash(currency, value, day)),
                List.of(new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null)));
    }

    @Test
    void scopedUnsupportedActionPreservesEvidenceAndOnlyMarksAffectedCurrency() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "unsupported-scoped");
        var account = seedBoundBrokerAccount(scope);
        var base = "/api/ledger-accounts/" + account.accountId();
        var auth = sessionFor(owner);
        var raw = new byte[]{(byte) 0xf3, 0, 0x7f};
        var ref = new ExternalRef("ORDER", "opaque-unsupported-id");
        var input = new Input("fixture", "private-fixture-context", "UNKNOWN_KIND_900", "unclassified-source-date",
                "fixture-binary", raw, Optional.of(new OriginalPayment("RUB", "-99.0000")), java.util.Set.of(ref));
        confirmObservedDeposit(account, scope, "confirmed-rub", "RUB", "31.000000001", TRADE_DAY);
        confirmObservedDeposit(account, scope, "confirmed-usd", "USD", "7", TRADE_DAY);
        var observation = observations.append(owner, account.accountId(), scope, input);
        var assessed = new Evidence(UUID.randomUUID(), observation, "Type unsupported; only the affected currency is established", List.of(ref));
        for (int repeat = 0; repeat < 2; repeat++) {
            assertThat(brokerLedger.reviewUnresolved(owner, account.accountId(), assessed, Status.UNSUPPORTED,
                    "RUB", null, null, List.of())).isEqualTo(assessed.decisionId());
        }
        var stored = observations.find(owner, account.accountId(), observation).orElseThrow().input();
        assertThat(stored.payload()).isEqualTo(raw);
        assertThat(stored.refs()).containsExactly(ref);
        assertThat(stored.sourceTimeText()).isEqualTo("unclassified-source-date");
        assertThat(stored.sourceStatus()).isEqualTo("UNKNOWN_KIND_900");
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_broker_decision WHERE observation_id = :id")
                .param("id", observation).query(Long.class).single()).isOne();
        var decisionPath = base + "/decisions/" + assessed.decisionId();
        mvc.perform(get(decisionPath).with(auth))
                .andExpect(jsonPath("$.status").value("UNSUPPORTED"))
                .andExpect(jsonPath("$.evidence.basis").value(assessed.basis()))
                .andExpect(jsonPath("$.operationId").doesNotExist())
                .andExpect(jsonPath("$.affectedScope.currency").value("RUB"))
                .andExpect(jsonPath("$.affectedScope.affectedFrom").doesNotExist());
        var observationPath = base + "/observations/" + observation;
        var visible = mvc.perform(get(observationPath).with(auth))
                .andExpect(jsonPath("$.sourceStatus").value("UNKNOWN_KIND_900"))
                .andExpect(jsonPath("$.originalPayment.amountText").value("-99.0000"))
                .andExpect(jsonPath("$.payload").doesNotExist())
                .andExpect(jsonPath("$.requestContext").doesNotExist()).andReturn().getResponse().getContentAsString();
        assertThat(visible).doesNotContain("private-fixture-context", java.util.Base64.getEncoder().encodeToString(raw));
        var outsider = sessionFor(newOwner());
        for (var path : List.of(observationPath, decisionPath, base + "/cash")) {
            var forbidden = mvc.perform(get(path).param("asOf", CASH_DAY.toString()).with(outsider))
                    .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
            assertThat(forbidden).doesNotContain("UNKNOWN_KIND_900", ref.value(), assessed.basis());
        }
        // A missing date limits knowledge even before the first proven booking; it is not a zero or an invented date.
        for (var day : List.of(TRADE_DAY.minusDays(1), TRADE_DAY)) {
            var cutoff = mvc.perform(get(base + "/cash").param("asOf", day.toString()).with(auth))
                    .andExpect(jsonPath("$.currencies.RUB.status").value("PARTIAL"))
                    .andExpect(jsonPath("$.currencies.RUB.incompleteness[0].reason").value("UNSUPPORTED_ACTION"))
                    .andExpect(jsonPath("$.currencies.RUB.incompleteness[0].decisionId").value(assessed.decisionId().toString()))
                    .andExpect(jsonPath("$.currencies.RUB.confirmedTotal").doesNotExist());
            if (day.equals(TRADE_DAY)) {
                cutoff.andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").value("31.000000001"))
                        .andExpect(jsonPath("$.currencies.USD.confirmedTotal").value("7"))
                        .andExpect(jsonPath("$.currencies.USD.incompleteness").doesNotExist());
            } else {
                cutoff.andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").doesNotExist())
                        .andExpect(jsonPath("$.currencies.USD").doesNotExist());
            }
        }
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void weakIdentityCandidatesDoNotReplaceProvenTrades(boolean separatelyProved) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "weak-candidates-" + separatelyProved);
        var account = seedBoundBrokerAccount(scope);
        var base = "/api/ledger-accounts/" + account.accountId();
        var position = base + "/positions/" + instrument;
        var auth = sessionFor(owner);
        var first = confirmReplayTrade(account, scope, "candidate-A", true, "2", "10", TRADE_DAY);
        var second = confirmReplayTrade(account, scope, "candidate-B", true, "2", "10", TRADE_DAY);
        confirmObservedDeposit(account, scope, "independent-cash", "USD", "5", TRADE_DAY);
        var ref = new ExternalRef("EXECUTION", "weak-rename");
        var observed = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-10")));
        var uncertain = new Evidence(UUID.randomUUID(), observed, "Same amount and date do not identify an execution", List.of(ref));
        var reversed = List.of(second, first);
        brokerLedger.reviewUnresolved(owner, account.accountId(), uncertain, Status.CONFLICT, null, instrument, TRADE_DAY, reversed);
        brokerLedger.reviewUnresolved(owner, account.accountId(), uncertain, Status.CONFLICT, null, instrument, TRADE_DAY, List.of(first, second));
        assertThat(operationCount(account.ledgerId())).isEqualTo(3);
        assertThat(brokerLedger.operationEvidence(owner, account.accountId(), first).orElseThrow().status()).isEqualTo("CONFIRMED");
        assertThat(brokerLedger.operationEvidence(owner, account.accountId(), second).orElseThrow().status()).isEqualTo("CONFIRMED");
        mvc.perform(get(base + "/decisions/" + uncertain.decisionId()).with(auth))
                .andExpect(jsonPath("$.status").value("CONFLICT")).andExpect(jsonPath("$.operationId").doesNotExist())
                .andExpect(jsonPath("$.conflictingComponent").doesNotExist())
                .andExpect(jsonPath("$.evidence.basis").value(uncertain.basis()))
                .andExpect(jsonPath("$.affectedScope.candidateOperationIds", org.hamcrest.Matchers.containsInAnyOrder(first.toString(), second.toString())));
        mvc.perform(get(position).param("asOf", TRADE_DAY.minusDays(1).toString()).with(auth))
                .andExpect(jsonPath("$.incompleteness").doesNotExist());
        mvc.perform(get(position).param("asOf", TRADE_DAY.toString()).with(auth))
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.quantity").doesNotExist())
                .andExpect(jsonPath("$.confirmedQuantity").value("4"))
                .andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("20"))
                .andExpect(jsonPath("$.incompleteness[0].reason").value("AMBIGUOUS_LINK"))
                .andExpect(jsonPath("$.incompleteness[0].decisionId").value(uncertain.decisionId().toString()));
        mvc.perform(get(base + "/cash").param("asOf", CASH_DAY.toString()).with(auth))
                .andExpect(jsonPath("$.currencies.RUB.confirmedTotal").value("-20"))
                .andExpect(jsonPath("$.currencies.USD.confirmedTotal").value("5"));

        var resolved = separatelyProved
                ? confirmReplayTrade(account, scope, "verified-third-execution", true, "2", "10", TRADE_DAY) : first;
        var proofRef = new ExternalRef("EXECUTION", "verified-later");
        var proofObservation = evidenceObservation(account, scope, proofRef, Optional.of(new OriginalPayment("RUB", "-10")));
        var proof = new Evidence(UUID.randomUUID(), proofObservation,
                separatelyProved ? "Independent statement identifies a third execution" : "Independent statement identifies candidate A",
                List.of(proofRef));
        for (int i = 0; i < 2; i++) {
            assertThat(brokerLedger.resolveUncertainty(owner, account.accountId(), proof, resolved, uncertain.decisionId()))
                    .isEqualTo(proof.decisionId());
        }
        // An exact delivery retry of the original conflict cannot resurrect it.
        brokerLedger.reviewUnresolved(owner, account.accountId(), uncertain, Status.CONFLICT, null, instrument, TRADE_DAY, reversed);
        mvc.perform(get(position).param("asOf", TRADE_DAY.toString()).with(auth))
                .andExpect(jsonPath("$.confirmedQuantity").value(separatelyProved ? "6" : "4"))
                .andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value(separatelyProved ? "30" : "20"))
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.incompleteness").doesNotExist());
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), uncertain.decisionId()).orElseThrow().status())
                .isEqualTo(Status.CONFLICT);
        var resolution = brokerLedger.reviewDetails(owner, account.accountId(), proof.decisionId()).orElseThrow();
        assertThat(resolution.operationId()).isEqualTo(resolved);
        assertThat(resolution.resolvesDecisionId()).isEqualTo(uncertain.decisionId());
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY))
                .containsEntry("USD", amount("5")).hasEntrySatisfying("RUB", value ->
                        assertThat(value).isEqualByComparingTo(separatelyProved ? "-30" : "-20"));
        assertThat(operationCount(account.ledgerId())).isEqualTo(separatelyProved ? 4 : 3);
        verifyNoInteractions(publisher);
    }

    @Test
    void runtimeCanStoreScopedCandidatesButCannotReferenceAnotherJournal() {
        var scope = new Scope("fixture", Environment.SANDBOX, "runtime-candidates");
        var account = seedBoundBrokerAccount(scope);
        var other = seedBoundBrokerAccount(scope);
        var ownOperation = confirmReplayTrade(account, scope, "own-operation", true, "2", "10", TRADE_DAY);
        var foreignOperation = confirmReplayTrade(other, scope, "another-journal", true, "2", "10", TRADE_DAY);
        var reference = new ExternalRef("EXECUTION", "ambiguous-execution");
        var observed = evidenceObservation(account, scope, reference, Optional.empty());
        var decision = new Evidence(UUID.randomUUID(), observed, "Unproved relation", List.of(reference));
        asPortfolioRuntime(() -> {
            assertThat(brokerLedger.reviewUnresolved(owner, account.accountId(), decision, Status.CONFLICT,
                    null, instrument, TRADE_DAY, List.of(ownOperation))).isEqualTo(decision.decisionId());
            assertThat(brokerLedger.reviewDetails(owner, account.accountId(), decision.decisionId()).orElseThrow()
                    .affectedScope().candidateOperationIds()).containsExactly(ownOperation);
        });
        assertThatThrownBy(() -> asPortfolioRuntime(() -> brokerLedger.reviewUnresolved(owner, account.accountId(),
                decision, Status.CONFLICT, null, instrument, TRADE_DAY, List.of(foreignOperation))))
                .isInstanceOfSatisfying(DataIntegrityViolationException.class,
                        err -> assertThat(err.getMostSpecificCause()).isInstanceOfSatisfying(org.postgresql.util.PSQLException.class, sql -> {
                            assertThat(sql.getSQLState()).isEqualTo("23514");
                            assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_decision_gap_candidates");
                        }));
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), decision.decisionId())).isEmpty();
        assertThat(operationCount(account.ledgerId())).isOne();
        assertThat(operationCount(other.ledgerId())).isOne();
    }

    private void asPortfolioRuntime(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.sql("CREATE ROLE portfolio_runtime").update();
            var connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(reviewDataSource);
            try {
                for (String file : List.of("V8__manual_ledger_privileges.sql", "V10__manual_ledger_trade_write_guard_privileges.sql",
                        "V22__ledger_broker_observation_privileges.sql", "V25__ledger_canonical_evidence_privileges.sql")) {
                    org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                            new org.springframework.core.io.ClassPathResource("db/roles/" + file));
                }
            } finally {
                org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, reviewDataSource);
            }
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("portfolio_runtime");
            work.run();
            jdbc.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            tx.setRollbackOnly();
        });
    }

    @Test
    void brokerSaleWithoutKnownPredecessorKeepsCashButDoesNotProveAQuantityConflict() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "missing-predecessor");
        var account = seedBoundBrokerAccount(scope);
        var base = "/api/ledger-accounts/" + account.accountId();
        var auth = sessionFor(owner);
        var saleDay = TRADE_DAY.plusDays(1);
        ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("0"), "zero on the opening day", null, false, null));
        var sale = confirmReplayTrade(account, scope, "known-sale", false, "1", "5", saleDay);
        mvc.perform(get(base + "/positions/" + instrument).param("asOf", TRADE_DAY.minusDays(1).toString())
                        .with(auth))
                .andExpect(jsonPath("$.quantityStatus").value("ESTABLISHED")).andExpect(jsonPath("$.quantity").value("0"));
        mvc.perform(get(base + "/positions/" + instrument).param("asOf", TRADE_DAY.toString()).with(auth))
                .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.incompletenessReason").doesNotExist());
        mvc.perform(get(base + "/operations/" + sale + "/evidence").with(auth))
                .andExpect(jsonPath("$.kind").value("SELL")).andExpect(jsonPath("$.origins.length()").value(2));
        mvc.perform(get(base + "/cash").param("asOf", saleDay.toString()).with(auth))
                .andExpect(jsonPath("$.currencies.RUB").doesNotExist());
        mvc.perform(get(base + "/cash").param("asOf", CASH_DAY.toString()).with(auth))
                .andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").value("5"));
        assertThat(operationCount(account.ledgerId())).isOne();
        for (LocalDate day : List.of(saleDay, CASH_DAY.plusDays(30))) {
            mvc.perform(get(base + "/positions/" + instrument).param("asOf", day.toString()).with(auth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                    .andExpect(jsonPath("$.incompletenessReason").value("INSUFFICIENT_HOLDING_HISTORY"))
                    .andExpect(jsonPath("$.quantity").doesNotExist())
                    .andExpect(jsonPath("$.confirmedQuantity").doesNotExist())
                    .andExpect(jsonPath("$.confirmedBasis").doesNotExist());
        }
        verifyNoInteractions(publisher);
    }

    @Test
    void provedDateOnlyTradesReplayIndependentlyOfDeliveryAndKeepExactFraction() throws Exception {
        for (boolean sellFirst : List.of(false, true)) {
            var scope = new Scope("fixture", Environment.SANDBOX, "ordering-" + sellFirst);
            var account = seedBoundBrokerAccount(scope);
            ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                    UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("0"), "confirmed opening", null, false, null));
            Runnable buy = () -> confirmReplayTrade(account, scope, "execution-A", true, "3", "10", TRADE_DAY);
            Runnable sell = () -> confirmReplayTrade(account, scope, "execution-B", false, "1", "5", TRADE_DAY.plusDays(1));
            var positions = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
            if (sellFirst) {
                sell.run();
                mvc.perform(get(positions).param("asOf", TRADE_DAY.plusDays(1).toString()).with(sessionFor(owner)))
                        .andExpect(jsonPath("$.incompletenessReason").value("INSUFFICIENT_HOLDING_HISTORY"))
                        .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
                buy.run();
            } else {
                buy.run();
                sell.run();
            }
            mvc.perform(get(positions).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedQuantity").value("3"));
            mvc.perform(get(positions).param("asOf", TRADE_DAY.plusDays(1).toString()).with(sessionFor(owner)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                    .andExpect(jsonPath("$.incompletenessReason").doesNotExist())
                    .andExpect(jsonPath("$.confirmedQuantity").value("2"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("20"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost.denominator").value("3"));
            assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY)).hasEntrySatisfying("RUB",
                    total -> assertThat(total).isEqualByComparingTo("-5"));
        }
    }

    @Test
    void manualOversellIsRejectedAndAWithdrawnHoldingAssertionLeavesAConflict() throws Exception {
        var account = ledger.openManualAccount(owner);
        var opening = ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("1"), "complete manual opening", null, false, null));
        var sale = new Sale(instrument, amount("2"), amount("5"), "RUB", TRADE_DAY, cash("RUB", "10", CASH_DAY), Optional.empty());
        assertThatThrownBy(() -> ledger.recordSale(owner, account.accountId(), sale))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Sale exceeds recorded holdings");
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
        var adjustment = ledger.adjustPosition(owner, account.accountId(), instrument, new ManualLedgerService.PositionAdjustment(
                UUID.randomUUID(), opening, amount("1"), amount("2"), "asserted opening quantity", "manual fixture proof"));
        ledger.recordSale(owner, account.accountId(), sale);
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var request = get(path).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner));
        mvc.perform(request).andExpect(jsonPath("$.quantityStatus").value("ESTABLISHED"))
                .andExpect(jsonPath("$.quantity").value("0"));
        ledger.cancelPositionAdjustment(owner, account.accountId(), instrument, adjustment,
                new ManualLedgerService.PositionCancellation(UUID.randomUUID(), "withdraw the additional unit"));
        mvc.perform(request).andExpect(jsonPath("$.quantityStatus").value("CONFLICT"))
                .andExpect(jsonPath("$.incompletenessReason").doesNotExist())
                .andExpect(jsonPath("$.quantity").doesNotExist());
        assertCashOn(account.accountId(), CASH_DAY, "10");
        assertThat(operationCount(account.ledgerId())).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dateOnlySameDayKeepsOrderIndependentQuantityAndOnlyProvedBasis(boolean differentBasis) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "mixed-date-only-" + differentBasis);
        var account = seedBoundBrokerAccount(scope);
        ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), TRADE_DAY.minusDays(1), amount("0"), "confirmed opening", null, false, null));
        confirmReplayTrade(account, scope, "predecessor", true, "5", "50", TRADE_DAY);
        var sameDay = TRADE_DAY.plusDays(1);
        confirmReplayTrade(account, scope, "same-date-sale", false, "1", "30", sameDay);
        confirmReplayTrade(account, scope, "same-date-buy", true, "2", differentBasis ? "25" : "20", sameDay);
        var path = "/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument;
        var read = mvc.perform(get(path).param("asOf", sameDay.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.confirmedQuantity").value("6"));
        if (differentBasis) {
            read.andExpect(jsonPath("$.status").value("BASIS_CONFLICT"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist());
        } else {
            read.andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("60"));
        }
    }

    @Test
    void twoSameDayBuysWithUnknownBasisNeverDependOnDeliveryOrder() throws Exception {
        for (boolean disputedFirst : List.of(false, true)) {
            var scope = new Scope("fixture", Environment.SANDBOX, "unknown-purchase-cost-" + disputedFirst);
            var account = seedBoundBrokerAccount(scope);
            UUID disputed;
            if (disputedFirst) {
                disputed = confirmReplayTrade(account, scope, "cost-disputed", true, "2", "20", TRADE_DAY);
                confirmReplayTrade(account, scope, "cost-known", true, "2", "20", TRADE_DAY);
            } else {
                confirmReplayTrade(account, scope, "cost-known", true, "2", "20", TRADE_DAY);
                disputed = confirmReplayTrade(account, scope, "cost-disputed", true, "2", "20", TRADE_DAY);
            }
            var ref = new ExternalRef("EXECUTION", "cost-disputed");
            var dispute = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-25")));
            brokerLedger.reviewComponentConflict(owner, account.accountId(),
                    new Evidence(UUID.randomUUID(), dispute, "Contradictory purchase payment", List.of(ref)), disputed, Component.CASH);
            mvc.perform(get("/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument)
                            .param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BASIS_CONFLICT"))
                    .andExpect(jsonPath("$.confirmedQuantity").value("4"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist())
                    .andExpect(jsonPath("$.confirmedBasis.knownCapitalizedPurchaseFee").doesNotExist());
        }
    }

    @Test
    void provedCashTimeUsesMoscowMidnightWithoutLosingOriginalNanoseconds() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "moscow-day-boundary");
        var account = seedBoundBrokerAccount(scope);
        var utcDay = LocalDate.of(2026, 11, 22);
        var last = "2026-11-22T20:59:59.999999999Z";
        var first = "2026-11-23T00:00:00.000000000+03:00";
        var clock = "fixture-cash-clock";
        var one = confirmTimedDeposit(account, scope, "first", "1", utcDay, last, clock);
        var two = confirmTimedDeposit(account, scope, "second", "2", utcDay, first, clock);
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), utcDay)).hasEntrySatisfying("RUB",
                total -> assertThat(total).isEqualByComparingTo("1"));
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), utcDay.plusDays(1))).hasEntrySatisfying("RUB",
                total -> assertThat(total).isEqualByComparingTo("3"));
        var base = "/api/ledger-accounts/" + account.accountId() + "/operations/";
        mvc.perform(get(base + one + "/evidence").with(sessionFor(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.timing.CASH.time.original").value(last))
                .andExpect(jsonPath("$.timing.CASH.time.role").value("CASH_BOOKING"))
                .andExpect(jsonPath("$.timing.CASH.time.granularity").value("NANOSECOND"))
                .andExpect(jsonPath("$.timing.CASH.effectDay").value(utcDay.toString()));
        mvc.perform(get(base + two + "/evidence").with(sessionFor(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.timing.CASH.time.original").value(first))
                .andExpect(jsonPath("$.timing.CASH.effectDay").value(utcDay.plusDays(1).toString()))
                .andExpect(jsonPath("$.timing.CASH.reportZone").value("Europe/Moscow"))
                .andExpect(jsonPath("$.timing.CASH.zoneRulesVersion").isNotEmpty());
    }

    private UUID confirmTimedDeposit(ManualLedgerService.Account account, Scope scope, String refValue, String value,
                                     LocalDate date, String rawTime, String clock) {
        var ref = new ExternalRef("CASH_MOVEMENT", refValue);
        var observed = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "BOOKED", rawTime,
                "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", value)), java.util.Set.of(ref)));
        var time = new LedgerEffectTime(Role.CASH_BOOKING, Granularity.NANOSECOND, rawTime, clock, "statement proves booking nanoseconds");
        return brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Scoped statement", List.of(ref)),
                new CashFact(CashKind.DEPOSIT, cash("RUB", value, date)),
                List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null)), Map.of(Component.CASH, time));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ordered", "equal", "unrelated-clock", "overlap", "date-only"})
    void onlyProvedIntradayOrderJustifiesTheDependentResult(String scenario) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "intraday-" + scenario);
        var account = seedBoundBrokerAccount(scope);
        var day = LocalDate.of(2026, 11, 23);
        ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                UUID.randomUUID(), day.minusDays(1), amount("0"), "confirmed opening", null, false, null));
        var saleTime = switch (scenario) {
            case "equal" -> new LedgerEffectTime(Role.EXECUTION, Granularity.NANOSECOND,
                    "2026-11-23T00:00:00.123456700+03:00", "matching-clock", "same instant");
            case "unrelated-clock" -> new LedgerEffectTime(Role.EXECUTION, Granularity.NANOSECOND,
                    "2026-11-22T21:00:00.123456701Z", "unrelated-clock", "clock not synchronized");
            case "overlap" -> new LedgerEffectTime(Role.EXECUTION, Granularity.MICROSECOND,
                    "2026-11-22T21:00:00.123456Z", "matching-clock", "only microseconds evidenced");
            case "date-only" -> LedgerEffectTime.reportDate(Role.EXECUTION, day.toString(), "report day only");
            default -> new LedgerEffectTime(Role.EXECUTION, Granularity.NANOSECOND,
                    "2026-11-22T21:00:00.123456701Z", "matching-clock", "synchronized execution clock");
        };
        var sale = confirmTimedTrade(account, scope, "first-delivery", false, saleTime);
        var buyTime = new LedgerEffectTime(Role.EXECUTION, Granularity.NANOSECOND,
                "2026-11-22T21:00:00.123456700Z", "matching-clock", "synchronized execution clock");
        confirmTimedTrade(account, scope, "last-delivery", true, buyTime);
        var base = "/api/ledger-accounts/" + account.accountId();
        var read = mvc.perform(get(base + "/positions/" + instrument).param("asOf", day.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").doesNotExist());
        if (scenario.equals("ordered")) {
            read.andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                    .andExpect(jsonPath("$.confirmedQuantity").value("0"));
        } else {
            read.andExpect(jsonPath("$.quantityStatus").value("CONFLICT"))
                    .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        }
        if (scenario.equals("date-only")) {
            mvc.perform(get(base + "/operations/" + sale + "/evidence").with(sessionFor(owner)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.timing.INSTRUMENT.time.original").value(day.toString()))
                    .andExpect(jsonPath("$.timing.INSTRUMENT.time.granularity").value("DATE_ONLY"))
                    .andExpect(jsonPath("$.timing.INSTRUMENT.time.clock").doesNotExist());
        }
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), day)).hasEntrySatisfying("RUB",
                total -> assertThat(total).isEqualByComparingTo("3"));
    }

    private UUID confirmTimedTrade(ManualLedgerService.Account account, Scope scope, String id, boolean buy, LedgerEffectTime time) {
        return confirmTimedTrade(account, scope, id, buy, time, "1");
    }

    private UUID confirmTimedTrade(ManualLedgerService.Account account, Scope scope, String id, boolean buy, LedgerEffectTime time, String quantity) {
        return confirmTimedTrade(account, scope, id, buy, time, quantity, buy ? "10" : "13");
    }

    private UUID confirmTimedTrade(ManualLedgerService.Account account, Scope scope, String id, boolean buy,
                                   LedgerEffectTime time, String quantity, String unitPrice) {
        var ref = new ExternalRef("EXECUTION", id);
        var unit = amount(unitPrice);
        var payment = (buy ? "-" : "") + unit.multiply(amount(quantity)).toPlainString();
        var observed = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "EXECUTED",
                time.original(), "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", payment)), java.util.Set.of(ref)));
        var day = time.day();
        BrokerLedgerService.Fact trade = buy
                ? new Buy(new Purchase(instrument, amount(quantity), unit, "RUB", day, cash("RUB", payment, day), Optional.empty()))
                : new BrokerLedgerService.Sell(new Sale(instrument, amount(quantity), unit, "RUB", day, cash("RUB", payment, day), Optional.empty()));
        return brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observed, "Scoped execution proof", List.of(ref)),
                trade, List.of(new Origin(Component.CASH, observed, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observed, OriginMode.DERIVED, "quantity", "fixture:v1", "1")),
                Map.of(Component.INSTRUMENT, time));
    }

    @Test
    void provedBrokerCancellationTargetsOnlyTheComponentAndConflictsWithItsActiveAdjustment() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "cancel-scoped-effect");
        var account = seedBoundBrokerAccount(scope);
        var parent = new ExternalRef("ORDER", "partly-executed-order");
        var firstRef = new ExternalRef("EXECUTION", "fill-1");
        var original = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "EXECUTED",
                null, "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", "-120")), java.util.Set.of(firstRef, parent)));
        var feeDay = CASH_DAY.plusDays(2);
        var bought = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), original, "First execution of order", List.of(firstRef, parent)),
                new Buy(purchase(instrument, cash("RUB", "-120", CASH_DAY), Optional.of(new Fee(cash("RUB", "-2", feeDay), FeeTreatment.SEPARATE)))),
                List.of(new Origin(Component.CASH, original, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, original, OriginMode.DERIVED, "quantity", "fixture:v1", "3"),
                        new Origin(Component.FEE, original, OriginMode.DERIVED, "fee", "fixture:v1", "-2")));
        confirmReplayTrade(account, scope, "fill-2", true, "2", "70", TRADE_DAY.plusDays(1), parent);
        confirmObservedDeposit(account, scope, "independent-deposit", "USD", "7", CASH_DAY);
        var adjustment = UUID.randomUUID();
        ledger.adjustPosition(owner, account.accountId(), instrument, new ManualLedgerService.PositionAdjustment(
                adjustment, bought, amount("3"), amount("4"), "correct a missing unit", "independent statement"));
        var path = "/api/ledger-accounts/" + account.accountId();
        var positions = path + "/positions/" + instrument;
        var revision = """
                {"commandId":"%s","expectedVersion":"%s","action":"CANCEL","reason":"not permitted"}
                """.formatted(UUID.randomUUID(), bought);
        mvc.perform(post(path + "/operations/" + bought + "/revisions").with(sessionFor(owner))
                .contentType("application/json").content(revision)).andExpect(status().isNotFound());

        var similarRef = new ExternalRef("EXECUTION", "fill-1-similar");
        var uncertain = cancellationObservation(account, scope, similarRef);
        brokerLedger.review(owner, account.accountId(), new Evidence(UUID.randomUUID(), uncertain, "Target is unproved", List.of(similarRef)),
                Status.PARTIAL, null);
        var getPosition = get(positions).param("asOf", TRADE_DAY.plusDays(1).toString()).with(sessionFor(owner));
        mvc.perform(getPosition).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MANUAL_ADJUSTMENT"))
                .andExpect(jsonPath("$.confirmedQuantity").value("6"));

        var remainder = cancellationObservation(account, scope, parent);
        var remainderProof = new Evidence(UUID.randomUUID(), remainder, "Proof covers only the unfilled quantity of the related order", List.of(parent));
        brokerLedger.recordOrderRemainderCancellation(owner, account.accountId(), remainderProof, bought);
        mvc.perform(getPosition).andExpect(status().isOk()).andExpect(jsonPath("$.confirmedQuantity").value("6"));

        var canceled = cancellationObservation(account, scope, firstRef);
        var clear = new Evidence(UUID.randomUUID(), canceled, "Evidence cancels the delivery of the identified first fill only", List.of(firstRef));
        assertThatThrownBy(() -> brokerLedger.cancelConfirmedEffect(owner, account.accountId(), clear, bought, Component.INSTRUMENT, uncertain))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("proven local target");
        assertThat(brokerLedger.reviewDetails(owner, account.accountId(), clear.decisionId())).isEmpty();
        for (int i = 0; i < 2; i++) {
            assertThat(brokerLedger.cancelConfirmedEffect(owner, account.accountId(), clear, bought, Component.INSTRUMENT, original))
                    .isEqualTo(clear.decisionId());
        }
        mvc.perform(getPosition).andExpect(status().isOk()).andExpect(jsonPath("$.quantityStatus").value("CONFLICT"))
                .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), CASH_DAY)).hasEntrySatisfying("RUB",
                total -> assertThat(total).isEqualByComparingTo("-190"));
        var money = brokerLedger.confirmedCash(owner, account.accountId(), feeDay);
        assertThat(money).hasEntrySatisfying("RUB", total -> assertThat(total).isEqualByComparingTo("-192"))
                .hasEntrySatisfying("USD", total -> assertThat(total).isEqualByComparingTo("7"));
        ledger.cancelPositionAdjustment(owner, account.accountId(), instrument, adjustment,
                new ManualLedgerService.PositionCancellation(UUID.randomUUID(), "withdraw adjustment"));
        mvc.perform(getPosition).andExpect(status().isOk()).andExpect(jsonPath("$.confirmedQuantity").value("2"))
                .andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("70"));
        mvc.perform(get(positions).param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").doesNotExist())
                .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        mvc.perform(get(path + "/operations/" + bought + "/evidence").with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cancellations.length()").value(2))
                .andExpect(jsonPath("$.origins.length()").value(3));
        assertThat(observations.find(owner, account.accountId(), original).orElseThrow().input().payment())
                .contains(new OriginalPayment("RUB", "-120"));
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", bought).query(BigDecimal.class).single()).isEqualByComparingTo("3");
        assertThat(operationCount(account.ledgerId())).isEqualTo(3);
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingOnlyACashOrFeeEffectDoesNotRemoveTheIndependentlyProvedSecurities(boolean cancelFee) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "cancel-money-" + cancelFee);
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("EXECUTION", "fill-with-independent-cash");
        var original = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-120")));
        var feeDay = CASH_DAY.plusDays(1);
        var op = brokerLedger.confirm(owner, account.accountId(),
                new Evidence(UUID.randomUUID(), original, "proved fill and quoted flows", List.of(ref)),
                new Buy(purchase(instrument, cash("RUB", "-120", CASH_DAY),
                        Optional.of(new Fee(cash("RUB", "-2", feeDay), FeeTreatment.SEPARATE)))),
                List.of(new Origin(Component.CASH, original, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, original, OriginMode.DERIVED, "quantity", "fixture:v1", "3"),
                        new Origin(Component.FEE, original, OriginMode.DERIVED, "fee", "fixture:v1", "-2")));
        var dividendRef = new ExternalRef("CASH_MOVEMENT", "historical-dividend");
        var dividend = evidenceObservation(account, scope, dividendRef, Optional.of(new OriginalPayment("USD", "5")));
        brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), dividend, "historical apply", List.of(dividendRef)),
                new BrokerLedgerService.Dividend(cash("USD", "5", CASH_DAY), Optional.empty()),
                List.of(new Origin(Component.CASH, dividend, OriginMode.OBSERVED, "payment", null, null)));
        var cancel = cancellationObservation(account, scope, ref);
        brokerLedger.cancelConfirmedEffect(owner, account.accountId(), new Evidence(UUID.randomUUID(), cancel, "component-specific cancellation", List.of(ref)),
                op, cancelFee ? Component.FEE : Component.CASH, original);
        var path = "/api/ledger-accounts/" + account.accountId();
        var read = mvc.perform(get(path + "/positions/" + instrument).param("asOf", feeDay.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedQuantity").value("3"));
        if (cancelFee) {
            read.andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("120"));
        } else {
            read.andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist())
                    .andExpect(jsonPath("$.confirmedBasis.knownCapitalizedPurchaseFee.numerator").value("2"));
        }
        assertThat(brokerLedger.confirmedCash(owner, account.accountId(), feeDay))
                .hasEntrySatisfying("RUB", balance -> assertThat(balance).isEqualByComparingTo(cancelFee ? "-120" : "-2"))
                .hasEntrySatisfying("USD", balance -> assertThat(balance).isEqualByComparingTo("5"));
        verifyNoInteractions(publisher);
    }

    @Test
    void deliveredEvidenceRequiresLocalAdjudicationAndBootstrapCannotQueuePayout() {
        verifyDeliveredDividend("bootstrap", false);
        verifyDeliveredDividend("live", true);
    }

    @Autowired private com.mikhail.portfolio.events.BrokerImportInbox importInbox;

    private void verifyDeliveredDividend(String mode, boolean expectedNotice) {
        var scope = new Scope("fixture", Environment.SANDBOX, "delivery-" + mode);
        var account = seedBoundBrokerAccount(scope);
        jdbc.sql("""
                INSERT INTO telegram_binding(user_id,chat_id,proof_fingerprint,generation,grant_fingerprint,expires_at)
                VALUES (:owner,:owner,'fixture',:generation,:grant,statement_timestamp()+interval '1 hour')
                ON CONFLICT (user_id) DO NOTHING
                """).param("owner",owner).param("generation",UUID.randomUUID()).param("grant",UUID.randomUUID().toString()).update();
        var ref=new ExternalRef("CASH_MOVEMENT","notice-"+mode);
        var raw=evidenceObservation(account,scope,ref,Optional.of(new OriginalPayment("USD","5")));
        var evidence=new Evidence(UUID.randomUUID(),raw,"fixture confirmed dividend",List.of(ref));
        var fact=new BrokerLedgerService.Dividend(cash("USD","5",CASH_DAY),Optional.empty());
        var origins=List.of(new Origin(Component.CASH,raw,OriginMode.OBSERVED,"payment",null,null));
        var run=UUID.randomUUID();
        var context=com.mikhail.events.Inbox.hash("fixture-"+mode);
        assertThat(importInbox.authorize(owner,account.accountId(),run,1,context,mode)).isTrue();
        assertThat(importInbox.confirmDelivered(owner,account.accountId(),run,1,evidence,fact,origins,java.util.Map.of(),true,true)).isEmpty();
        var digest=jdbc.sql("SELECT encode(sha256(payload),'hex') FROM ledger_broker_observation WHERE id=:id")
                .param("id",raw).query(String.class).single();
        var refs=List.of(new com.mikhail.common.events.BrokerImportV1.Observation(raw,digest));
        var page=new com.mikhail.common.events.BrokerImportV1(1,UUID.randomUUID(),account.accountId(),run,1,run,context,mode,
                1,null,com.mikhail.events.ImportDigests.page(context,1,null,true,refs),refs,true,false,List.of());
        var entry=new org.apache.kafka.clients.consumer.ConsumerRecord<>(com.mikhail.common.events.BrokerImportV1.PAGE,
                0,0L,page.key(),new tools.jackson.databind.ObjectMapper().writeValueAsString(page));
        entry.headers().add("event-id",page.eventId().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertThat(importInbox.record(entry)).isEqualTo(com.mikhail.events.KafkaInboxPoller.Disposition.APPLIED);
        assertThat(operationCount(account.ledgerId())).isZero();
        var operation=importInbox.confirmDelivered(owner,account.accountId(),run,1,evidence,fact,origins,java.util.Map.of(),true,true).orElseThrow();
        assertThat(importInbox.confirmDelivered(owner,account.accountId(),run,1,evidence,fact,origins,java.util.Map.of(),true,true)).contains(operation);
        assertThat(operationCount(account.ledgerId())).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM payout_notification_candidate WHERE effect_id=:id")
                .param("id",operation).query(Integer.class).single()).isEqualTo(expectedNotice ? 1 : 0);
        assertThat(brokerLedger.confirmedCash(owner,account.accountId(),CASH_DAY)).hasEntrySatisfying("USD",
                balance -> assertThat(balance).isEqualByComparingTo("5"));
    }

    private UUID cancellationObservation(ManualLedgerService.Account account, Scope scope, ExternalRef ref) {
        return observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "CANCELED",
                "2026-11-28", "fixture-binary", new byte[]{9}, Optional.empty(), java.util.Set.of(ref)));
    }

    @ParameterizedTest
    @ValueSource(ints = {12, 13})
    void manyPurchasesRetainAcquisitionAndKnownFeesDespiteOneFeeConflict(int purchases) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "replay-many-purchases-" + purchases);
        var account = seedBoundBrokerAccount(scope);
        for (int i = 0; i < purchases; i++) {
            var ref = new ExternalRef("EXECUTION", "fill-" + i);
            var original = evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "-10")));
            var op = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), original, "Confirmed buy", List.of(ref)),
                    new Buy(new Purchase(instrument, amount("1"), amount("10"), "RUB", TRADE_DAY, cash("RUB", "-10", CASH_DAY),
                            Optional.of(new Fee(cash("RUB", "-1", CASH_DAY), FeeTreatment.SEPARATE)))),
                    List.of(new Origin(Component.CASH, original, OriginMode.OBSERVED, "payment", null, null),
                            new Origin(Component.INSTRUMENT, original, OriginMode.DERIVED, "quantity", "fixture:v1", "1"),
                            new Origin(Component.FEE, original, OriginMode.DERIVED, "fee", "fixture:v1", "-1")));
            if (i == 0) {
                var refute = new ExternalRef("REVISION", "fee-dispute");
                var dispute = evidenceObservation(account, scope, refute, Optional.of(new OriginalPayment("RUB", "-2")));
                brokerLedger.reviewComponentConflict(owner, account.accountId(),
                        new Evidence(UUID.randomUUID(), dispute, "Contradictory fee for fill-0", List.of(refute)), op, Component.FEE);
            }
        }
        mvc.perform(get("/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument)
                        .param("asOf", TRADE_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BASIS_CONFLICT"))
                .andExpect(jsonPath("$.confirmedQuantity").value(Integer.toString(purchases)))
                .andExpect(jsonPath("$.confirmedBasis.acquisitionCost.numerator").value(Integer.toString(purchases * 10)))
                .andExpect(jsonPath("$.confirmedBasis.knownCapitalizedPurchaseFee.numerator").value(Integer.toString(purchases - 1)))
                .andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replayBudgetDoesNotEraseQuantityProvedByRequiredPredecessor(boolean comparable) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "replay-required-predecessor-" + comparable);
        var account = seedBoundBrokerAccount(scope);
        var day = LocalDate.of(2026, 11, 23);
        confirmTimedTrade(account, scope, "delivered-first", false,
                new LedgerEffectTime(Role.EXECUTION, Granularity.SECOND, "2026-11-23T13:00:00+03:00", "clock", "Proved sale time"));
        confirmTimedTrade(account, scope, "delivered-second", true,
                new LedgerEffectTime(Role.EXECUTION, Granularity.SECOND, "2026-11-23T12:00:00+03:00",
                        comparable ? "clock" : "other clock", "Proved buy time"), "2");
        for (int i = 0; i < 11; i++) confirmReplayTrade(account, scope, "unordered-" + i, true, "1", "30", day);

        var result = mvc.perform(get("/api/ledger-accounts/" + account.accountId() + "/positions/" + instrument)
                        .param("asOf", day.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedBasis.acquisitionCost").doesNotExist());
        if (comparable) {
            result.andExpect(jsonPath("$.status").value("ORDER_PARTIAL")).andExpect(jsonPath("$.confirmedQuantity").value("12"))
                    .andExpect(jsonPath("$.confirmedBasis.knownCapitalizedPurchaseFee.numerator").value("0"));
        } else {
            result.andExpect(jsonPath("$.status").value("CONFLICT")).andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        }
    }

    @ParameterizedTest
    @CsvSource({"7, false, same", "7, true, same", "8, false, same", "8, true, same",
            "11, false, next", "11, true, next", "11, true, partial", "11, true, tied"})
    void provedFullCloseIsolatesReopenedBasisInReadback(int extraBuys, boolean reverse, String scenario) throws Exception {
        var fixture = seedReopenedPosition(extraBuys, reverse, scenario);
        var path = "/api/ledger-accounts/" + fixture.account().accountId() + "/positions/" + instrument;
        if (scenario.equals("next") || scenario.equals("partial")) {
            mvc.perform(get(path).param("asOf", fixture.day().minusDays(1).toString()).with(sessionFor(owner)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ORDER_PARTIAL"))
                    .andExpect(jsonPath("$.confirmedQuantity").value("21"))
                    .andExpect(jsonPath("$.confirmedBasis.acquisitionCost").doesNotExist());
        }
        var result = mvc.perform(get(path).param("asOf", fixture.day().toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantityStatus").value("PARTIAL_HISTORY"))
                .andExpect(jsonPath("$.confirmedQuantity").value(scenario.equals("partial") ? "3" : "2"));
        if (scenario.equals("partial") || scenario.equals("tied")) {
            result.andExpect(jsonPath("$.status").value("ORDER_PARTIAL"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist());
        } else {
            result.andExpect(jsonPath("$.status").value("PARTIAL_HISTORY"))
                    .andExpect(jsonPath("$.confirmedBasis.acquisitionCost.numerator").value("60"))
                    .andExpect(jsonPath("$.confirmedBasis.knownCapitalizedPurchaseFee.numerator").value("0"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost.numerator").value("60"))
                    .andExpect(jsonPath("$.confirmedBasis.totalCost.denominator").value("1"));
        }
        verifyNoInteractions(publisher);
    }

    @Test
    void earlierOrderPartialDoesNotRejectAdjustmentOfReopenedHolding() throws Exception {
        var fixture = seedReopenedPosition(11, true, "next");
        var accountId = fixture.account().accountId();
        var command = new ManualLedgerService.PositionAdjustment(UUID.randomUUID(), fixture.reopened(), amount("2"), amount("3"),
                "quantity correction after reopening", "local supporting document");

        assertThat(ledger.adjustPosition(owner, accountId, instrument, command)).isEqualTo(command.commandId());
        assertThat(ledger.positionEvents(owner, accountId, instrument).adjustments()).singleElement()
                .satisfies(event -> assertThat(event.targetId()).isEqualTo(fixture.reopened()));
        assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :id")
                .param("id", fixture.reopened()).query(BigDecimal.class).single()).isEqualByComparingTo("2");
        mvc.perform(get("/api/ledger-accounts/" + accountId + "/positions/" + instrument)
                        .param("asOf", fixture.day().toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MANUAL_ADJUSTMENT"))
                .andExpect(jsonPath("$.confirmedQuantity").value("3"))
                .andExpect(jsonPath("$.confirmedBasis.totalCost").doesNotExist());
        verifyNoInteractions(publisher);
    }

    private record ReopenedPosition(ManualLedgerService.Account account, LocalDate day, UUID reopened) {}
    private record ReplayFill(String id, LocalDate day, int hour, boolean buy, int quantity, String unitPrice) {}

    private ReopenedPosition seedReopenedPosition(int extraBuys, boolean reverse, String scenario) {
        var scope = new Scope("fixture", Environment.SANDBOX, "reopened-position");
        var account = seedBoundBrokerAccount(scope);
        var day = LocalDate.of(2026, 11, 23);
        var reopenedDay = scenario.equals("next") || scenario.equals("partial") ? day.plusDays(1) : day;
        var fills = new java.util.ArrayList<ReplayFill>();
        fills.add(new ReplayFill("initial", day, 9, true, 10, "10"));
        fills.add(new ReplayFill("sale", day, 10, false, 1, "13"));
        fills.add(new ReplayFill("buy", day, 10, true, 1, "20"));
        for (int i = 0; i < extraBuys; i++) fills.add(new ReplayFill("extra-" + i, day, 11, true, 1, "10"));
        fills.add(new ReplayFill("close", reopenedDay, 12, false, 10 + extraBuys - (scenario.equals("partial") ? 1 : 0), "13"));
        fills.add(new ReplayFill("reopen", reopenedDay, scenario.equals("tied") ? 12 : 13, true, 2, "30"));
        UUID reopened = null;
        for (var fill : reverse ? fills.reversed() : fills) {
            var time = new LedgerEffectTime(Role.EXECUTION, Granularity.SECOND,
                    "%sT%02d:00:00+03:00".formatted(fill.day(), fill.hour()), "fixture-clock", "Scoped execution proof");
            var operation = confirmTimedTrade(account, scope, fill.id(), fill.buy(), time, Integer.toString(fill.quantity()), fill.unitPrice());
            if (fill.id().equals("reopen")) reopened = operation;
        }
        return new ReopenedPosition(account, reopenedDay, java.util.Objects.requireNonNull(reopened));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationAndConflictOfSameCashComponentConverge(boolean cancellationFirst) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "cancel-conflict-cash-" + cancellationFirst);
        var account = seedBoundBrokerAccount(scope);
        var ref = new ExternalRef("CASH_MOVEMENT", "subject");
        var day = CASH_DAY.plusDays(1);
        var subject = confirmObservedDeposit(account, scope, ref.value(), "RUB", "100", day);
        var origin = brokerLedger.operationEvidence(owner, account.accountId(), subject).orElseThrow().origins().getFirst().observationId();
        confirmObservedDeposit(account, scope, "independent-rub", "RUB", "7", CASH_DAY);
        confirmObservedDeposit(account, scope, "independent-usd", "USD", "3", CASH_DAY);
        var cancellation = new Evidence(UUID.randomUUID(), cancellationObservation(account, scope, ref), "Cancellation of identified booking", List.of(ref));
        var conflict = new Evidence(UUID.randomUUID(), evidenceObservation(account, scope, ref, Optional.of(new OriginalPayment("RUB", "120"))),
                "Incompatible state of the same booking", List.of(ref));
        Runnable cancel = () -> brokerLedger.cancelConfirmedEffect(owner, account.accountId(), cancellation, subject, Component.CASH, origin);
        Runnable dispute = () -> brokerLedger.reviewComponentConflict(owner, account.accountId(), conflict, subject, Component.CASH);
        if (cancellationFirst) {
            cancel.run();
            dispute.run();
        } else {
            dispute.run();
            cancel.run();
        }
        cancel.run();
        dispute.run();
        var base = "/api/ledger-accounts/" + account.accountId();
        var header = sessionFor(owner);
        mvc.perform(get(base + "/cash").param("asOf", CASH_DAY.toString()).with(header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currencies.RUB.confirmedTotal").value("7"));
        mvc.perform(get(base + "/cash").param("asOf", day.toString()).with(header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.currencies.RUB.status").value("CONFLICT"))
                .andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").value("7"))
                .andExpect(jsonPath("$.currencies.RUB.confirmedTotal").doesNotExist())
                .andExpect(jsonPath("$.currencies.USD.confirmedTotal").value("3"));
        mvc.perform(get(base + "/operations/" + subject + "/evidence").with(header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.decisions.length()").value(3)).andExpect(jsonPath("$.cancellations.length()").value(1));
        assertThat(jdbc.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :id")
                .param("id", subject).query(BigDecimal.class).single()).isEqualByComparingTo("100");
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sourceCalendarDateWithUnknownMappingDoesNotBecomeABookedMoscowDay(boolean provedMoscowDay) throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "calendar-day-" + provedMoscowDay);
        var account = seedBoundBrokerAccount(scope);
        confirmObservedDeposit(account, scope, "independent-rub", "RUB", "7", CASH_DAY);
        confirmObservedDeposit(account, scope, "independent-usd", "USD", "3", CASH_DAY);
        var dateText = CASH_DAY.toString();
        var rawTime = provedMoscowDay ? LedgerEffectTime.reportDate(Role.CASH_BOOKING, dateText, "Statement proves the Moscow booking day")
                : LedgerEffectTime.sourceDate(Role.CASH_BOOKING, dateText, "Statement did not specify the applicable settlement calendar");
        var ref = new ExternalRef("CASH_MOVEMENT", "known-money-unknown-day");
        var origin = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "BOOKED", dateText,
                "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", "100")), java.util.Set.of(ref)));
        var op = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), origin, "Proved amount", List.of(ref)),
                new CashFact(CashKind.DEPOSIT, cash("RUB", "100", CASH_DAY)),
                List.of(new Origin(Component.CASH, origin, OriginMode.OBSERVED, "payment", null, null)), Map.of(Component.CASH, rawTime));
        var base = "/api/ledger-accounts/" + account.accountId();
        for (var day : List.of(CASH_DAY.minusDays(1), CASH_DAY, CASH_DAY.plusDays(1))) {
            var read = mvc.perform(get(base + "/cash").param("asOf", day.toString()).with(sessionFor(owner)))
                    .andExpect(status().isOk());
            if (provedMoscowDay) {
                if (day.isBefore(CASH_DAY)) read.andExpect(jsonPath("$.currencies.RUB").doesNotExist());
                else read.andExpect(jsonPath("$.currencies.RUB.confirmedTotal").value("107"));
            } else {
                read.andExpect(jsonPath("$.currencies.RUB.status").value("PARTIAL"))
                        .andExpect(jsonPath("$.currencies.RUB.confirmedTotal").doesNotExist());
                if (!day.isBefore(CASH_DAY)) read.andExpect(jsonPath("$.currencies.RUB.confirmedSubtotal").value("7"));
            }
            if (!day.isBefore(CASH_DAY)) read.andExpect(jsonPath("$.currencies.USD.confirmedTotal").value("3"));
        }
        var evidence = mvc.perform(get(base + "/operations/" + op + "/evidence").with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.timing.CASH.time.original").value(dateText))
                .andExpect(jsonPath("$.timing.CASH.time.granularity").value("DATE_ONLY"))
                .andExpect(jsonPath("$.timing.CASH.time.role").value("CASH_BOOKING"))
                .andExpect(jsonPath("$.timing.CASH.time.reportDayProved").value(provedMoscowDay));
        if (provedMoscowDay) evidence.andExpect(jsonPath("$.timing.CASH.effectDay").value(dateText));
        else evidence.andExpect(jsonPath("$.timing.CASH.effectDay").doesNotExist());
        assertThat(jdbc.sql("SELECT effect_day IS NULL FROM ledger_effect_time WHERE operation_id = :id")
                .param("id", op).query(Boolean.class).single()).isEqualTo(!provedMoscowDay);
        verifyNoInteractions(publisher);
    }

    @Test
    void unresolvedExecutionDatePreservesIndependentlyDatedCashAndPositionSubtotal() throws Exception {
        var scope = new Scope("fixture", Environment.SANDBOX, "unmapped-execution");
        var account = seedBoundBrokerAccount(scope);
        var sourceDay = TRADE_DAY.toString();
        var ref = new ExternalRef("EXECUTION", "undated-for-report");
        var original = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "EXECUTED", sourceDay,
                "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", "-10")), java.util.Set.of(ref)));
        var op = brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), original, "Proved execution and payment", List.of(ref)),
                new Buy(new Purchase(instrument, amount("1"), amount("10"), "RUB", TRADE_DAY, cash("RUB", "-10", CASH_DAY), Optional.empty())),
                List.of(new Origin(Component.CASH, original, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, original, OriginMode.DERIVED, "quantity", "fixture:v1", "1")),
                Map.of(Component.INSTRUMENT, LedgerEffectTime.sourceDate(Role.EXECUTION, sourceDay, "No calendar mapping")));
        var base = "/api/ledger-accounts/" + account.accountId();
        var position = get(base + "/positions/" + instrument).param("asOf", CASH_DAY.toString()).with(sessionFor(owner));
        mvc.perform(position).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DATE_PARTIAL"))
                .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        confirmReplayTrade(account, scope, "independent-execution", true, "2", "20", TRADE_DAY);
        mvc.perform(position).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DATE_PARTIAL"))
                .andExpect(jsonPath("$.quantity").doesNotExist()).andExpect(jsonPath("$.confirmedQuantity").value("2"))
                .andExpect(jsonPath("$.confirmedBasis").doesNotExist());
        mvc.perform(get(base + "/cash").param("asOf", CASH_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currencies.RUB.confirmedTotal").value("-30"));
        mvc.perform(get(base + "/operations/" + op + "/evidence").with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.timing.INSTRUMENT.time.original").value(sourceDay))
                .andExpect(jsonPath("$.timing.INSTRUMENT.effectDay").doesNotExist());

        confirmReplayTrade(account, scope, "dependent-sale", false, "3", "33", TRADE_DAY.plusDays(1));
        mvc.perform(position).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DATE_PARTIAL"))
                .andExpect(jsonPath("$.confirmedQuantity").doesNotExist());
        mvc.perform(get(base + "/cash").param("asOf", CASH_DAY.toString()).with(sessionFor(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currencies.RUB.confirmedTotal").value("3"));
    }

    private UUID confirmReplayTrade(ManualLedgerService.Account account, Scope scope, String execution, boolean buy,
                                    String quantity, String absoluteCash, LocalDate date) {
        return confirmReplayTrade(account, scope, execution, buy, quantity, absoluteCash, date, null);
    }

    private UUID confirmReplayTrade(ManualLedgerService.Account account, Scope scope, String execution, boolean buy,
                                    String quantity, String absoluteCash, LocalDate date, ExternalRef order) {
        var signedCash = buy ? "-" + absoluteCash : absoluteCash;
        var ref = new ExternalRef("EXECUTION", execution);
        var refs = order == null ? List.of(ref) : List.of(ref, order);
        var observation = observations.append(owner, account.accountId(), scope, new Input("fixture", "statement", "EXECUTED", null,
                "fixture-binary", new byte[]{1}, Optional.of(new OriginalPayment("RUB", signedCash)), java.util.Set.copyOf(refs)));
        BrokerLedgerService.Fact trade = buy
                ? new Buy(new Purchase(instrument, amount(quantity), amount("5"), "RUB", date,
                    cash("RUB", signedCash, CASH_DAY), Optional.empty()))
                : new BrokerLedgerService.Sell(new Sale(instrument, amount(quantity), amount("5"), "RUB", date,
                    cash("RUB", signedCash, CASH_DAY), Optional.empty()));
        return brokerLedger.confirm(owner, account.accountId(), new Evidence(UUID.randomUUID(), observation, "Scoped execution proof", refs),
                trade, List.of(new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, observation, OriginMode.DERIVED, "quantity", "fixture:v1", quantity)));
    }

    private UUID evidenceObservation(ManualLedgerService.Account account, Scope scope, ExternalRef ref,
                                     Optional<OriginalPayment> payment) {
        return observations.append(owner, account.accountId(), scope, new Input("fixture-operations", "range=fixture-1",
                "EXTERNAL_STATUS", "2026-11-23T00:30:00.123456789+03:00", "fixture-binary", new byte[]{1, 0, 3},
                payment, java.util.Set.of(ref)));
    }

    private ManualLedgerService.Account seedBoundBrokerAccount(Scope scope) {
        var account = new ManualLedgerService.Account(UUID.randomUUID(), UUID.randomUUID());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                    .param("id", account.accountId()).param("owner", owner).update();
            jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:ledger, :account)")
                    .param("ledger", account.ledgerId()).param("account", account.accountId()).update();
            jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, :source, :env)")
                    .param("ledger", account.ledgerId()).param("source", scope.broker()).param("env", scope.environment().name()).update();
            jdbc.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:ledger, :ref)")
                    .param("ledger", account.ledgerId()).param("ref", scope.externalAccountRef()).update();
        });
        return account;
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
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_dividend_tax WHERE operation_id = :id")
                .param("id", operation).query(Long.class).single()).isZero();
    }

    @Test
    void alreadyWithheldDividendTaxDoesNotReduceTheNetCreditAgain() {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-300", CASH_DAY), Optional.empty()));
        var before = ledger.position(owner, account.accountId(), instrument);
        var payout = cash("RUB", "87", CASH_DAY.plusDays(2));
        var tax = cash("RUB", "-13", CASH_DAY.plusDays(1));

        var operation = ledger.recordDividend(owner, account.accountId(), payout,
                Optional.of(new DividendTax(tax, TaxTreatment.INCLUDED_IN_CASH)));

        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyEntriesOf(java.util.Map.of("RUB", amount("-213")));
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(before);
        assertPostedCashOnly(operation, "DIVIDEND", payout);
        assertTaxFact(operation, tax, "INCLUDED_IN_CASH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUB", "USD"})
    void separatelyDebitedDividendTaxAppliesOnceInItsOwnCurrencyAndDate(String currency) {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-300", CASH_DAY), Optional.empty()));
        var before = ledger.position(owner, account.accountId(), instrument);
        var payout = cash("RUB", "100", CASH_DAY.plusDays(2));
        var tax = cash(currency, "RUB".equals(currency) ? "-13" : "-0.123456789", CASH_DAY.plusDays(6));

        var operation = ledger.recordDividend(owner, account.accountId(), payout,
                Optional.of(new DividendTax(tax, TaxTreatment.SEPARATE)));

        var expectedTotals = "RUB".equals(currency) ? java.util.Map.of("RUB", amount("-213"))
                : java.util.Map.of("RUB", amount("-200"), "USD", amount("-0.123456789"));
        assertCashOn(account.accountId(), payout.date().minusDays(1), "-300");
        assertCashOn(account.accountId(), payout.date(), "-200");
        assertCashOn(account.accountId(), tax.date().minusDays(1), "-200");
        assertThat(ledger.cashTotals(owner, account.accountId(), tax.date())).containsExactlyInAnyOrderEntriesOf(expectedTotals);
        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyInAnyOrderEntriesOf(expectedTotals);
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(before);
        assertPostedCashOnly(operation, "DIVIDEND", payout);
        assertTaxFact(operation, tax, "SEPARATE");
    }

    @Test
    void rejectsPositiveTaxAndIncludedTaxInDifferentCurrencyWithoutPosting() {
        var account = ledger.openManualAccount(owner);
        var dividend = cash("RUB", "87", CASH_DAY);
        assertThatThrownBy(() -> new DividendTax(cash("RUB", "13", CASH_DAY), TaxTreatment.SEPARATE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outflow");
        var mismatched = new DividendTax(cash("USD", "-13", CASH_DAY), TaxTreatment.INCLUDED_IN_CASH);
        assertThatThrownBy(() -> ledger.recordDividend(owner, account.accountId(), dividend, Optional.of(mismatched)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("currency of the credit");
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Test
    void anotherOwnerCannotBookDividendOrLinkedTax() {
        var account = ledger.openManualAccount(owner);
        long other = newOwner();
        var tax = new DividendTax(cash("RUB", "-13", CASH_DAY), TaxTreatment.SEPARATE);
        assertThatThrownBy(() -> ledger.recordDividend(other, account.accountId(), cash("RUB", "100", CASH_DAY), Optional.of(tax)))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    private void assertTaxFact(UUID operation, Cash expectedCash, String treatment) {
        var fact = jdbc.sql("""
                SELECT currency, amount, cash_date, treatment FROM ledger_dividend_tax WHERE operation_id = :id
                """).param("id", operation).query((rs, row) -> java.util.Map.entry(rs.getString("treatment"),
                        new Cash(rs.getString("currency"), rs.getBigDecimal("amount"),
                                rs.getObject("cash_date", LocalDate.class)))).single();
        assertThat(fact).isEqualTo(java.util.Map.entry(treatment, expectedCash));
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
        var outer = new TransactionTemplate(transactionManager);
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

    @ParameterizedTest
    @ValueSource(strings = {"SEPARATE", "INCLUDED_IN_CASH"})
    void confirmedFxMovesBothNativeAmountsWithIndependentDatesAndNoDoubleFee(String mode) {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-60", CASH_DAY), Optional.empty()));
        var before = ledger.position(owner, account.accountId(), instrument);
        var debit = cash("RUB", "-100.000000001", CASH_DAY.plusDays(2));
        var credit = cash("USD", "1.123456789", CASH_DAY.plusDays(3));
        var treatment = FeeTreatment.valueOf(mode);
        var fee = new Fee(treatment == FeeTreatment.SEPARATE
                ? cash("EUR", "-0.01", CASH_DAY.plusDays(4))
                : cash("RUB", "-0.01", debit.date()), treatment);
        var operation = ledger.recordCurrencyExchange(owner, account.accountId(), new CurrencyExchange(debit, credit, Optional.of(fee)));
        var totals = ledger.cashTotals(owner, account.accountId());
        assertThat(totals).containsEntry("RUB", amount("-160.000000001")).containsEntry("USD", amount("1.123456789"));
        if (treatment == FeeTreatment.SEPARATE) {
            assertThat(totals).hasSize(3).containsEntry("EUR", amount("-0.01"));
        } else {
            assertThat(totals).hasSize(2);
        }
        assertThat(jdbc.sql("""
                SELECT debit_currency, debit_amount, debit_date, credit_currency, credit_amount, credit_date
                FROM ledger_fx_exchange WHERE operation_id = :id
                """).param("id", operation).query((rs, row) -> List.of(
                        new Cash(rs.getString(1), rs.getBigDecimal(2), rs.getObject(3, LocalDate.class)),
                        new Cash(rs.getString(4), rs.getBigDecimal(5), rs.getObject(6, LocalDate.class)))).single())
                .containsExactly(debit, credit);
        assertThat(ledger.cashTotals(owner, account.accountId(), debit.date()))
                .containsOnlyKeys("RUB").containsEntry("RUB", amount("-160.000000001"));
        assertThat(ledger.cashTotals(owner, account.accountId(), credit.date()))
                .containsOnlyKeys("RUB", "USD").containsEntry("USD", amount("1.123456789"));
        assertThat(jdbc.sql("SELECT treatment FROM ledger_fee WHERE operation_id = :id")
                .param("id", operation).query(String.class).single()).isEqualTo(mode);
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(before);
    }

    @Test
    void invalidFxPairOrOtherOwnerDoesNotPostAnyLeg() {
        var account = ledger.openManualAccount(owner);
        var debit = cash("RUB", "-100", CASH_DAY);
        var credit = cash("USD", "1", CASH_DAY.plusDays(1));
        assertThatThrownBy(() -> new CurrencyExchange(debit, cash("RUB", "1", CASH_DAY), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different currencies");
        assertThatThrownBy(() -> new CurrencyExchange(credit, debit, Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outflow and inflow");
        var unrelatedFee = new Fee(cash("EUR", "-0.01", debit.date()), FeeTreatment.INCLUDED_IN_CASH);
        assertThatThrownBy(() -> new CurrencyExchange(debit, credit, Optional.of(unrelatedFee)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("same cash movement");
        long other = newOwner();
        assertThatThrownBy(() -> ledger.recordCurrencyExchange(other, account.accountId(),
                new CurrencyExchange(debit, credit, Optional.empty()))).isInstanceOf(NoSuchElementException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    @Test
    void bondTradePreservesAccruedInterestWithoutDoubleDebit() {
        var account = ledger.openManualAccount(owner);
        var total = cash("RUB", "-2954.535", CASH_DAY.plusDays(2));
        var interest = cash("RUB", "-37.035", CASH_DAY.plusDays(1));
        UUID operation = ledger.recordBondTrade(owner, account.accountId(), new BondTrade(true, instrument,
                amount("3"), new Nominal("RUB", amount("1000")), TRADE_DAY, TRADE_DAY.plusDays(1), total,
                Optional.of(new AccruedInterest(interest, FeeTreatment.INCLUDED_IN_CASH)), Optional.empty()));
        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyEntriesOf(java.util.Map.of("RUB", total.amount()));
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("3");
        assertThat(ledger.position(owner, account.accountId(), instrument).basis()).isEmpty();
        assertThat(jdbc.sql("""
                SELECT currency, amount, cash_date FROM ledger_bond_accrued_interest
                WHERE operation_id = :id AND treatment = 'INCLUDED_IN_CASH'
                """).param("id", operation).query((rs, row) -> new Cash(rs.getString(1), rs.getBigDecimal(2),
                        rs.getObject(3, LocalDate.class))).single()).isEqualTo(interest);
    }

    @Test
    void includedFeeCanReduceBondSaleNetCashBelowIncludedInterest() {
        var account = ledger.openManualAccount(owner).accountId();
        var nominal = new Nominal("RUB", amount("100"));
        var sale = TRADE_DAY.plusDays(5);
        var cashDay = sale.plusDays(2);
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("1"), nominal, TRADE_DAY,
                TRADE_DAY.plusDays(1), cash("RUB", "-100", CASH_DAY), Optional.empty(), Optional.empty()));

        ledger.recordBondTrade(owner, account, new BondTrade(false, instrument, amount("1"), nominal, sale,
                sale.plusDays(1), cash("RUB", "40", cashDay),
                Optional.of(new AccruedInterest(cash("RUB", "50", sale), FeeTreatment.INCLUDED_IN_CASH)),
                Optional.of(new Fee(cash("RUB", "-30", cashDay), FeeTreatment.INCLUDED_IN_CASH))));

        assertCashOn(account, cashDay.minusDays(1), "-100");
        assertCashOn(account, cashDay, "-60");
        assertThat(ledger.bondPosition(owner, account, instrument, cashDay).quantity()).isZero();
    }

    @Test
    void separateFeeDoesNotIncreaseTheLimitForIncludedBondSaleInterest() {
        assertThatThrownBy(() -> new BondTrade(false, instrument, amount("1"), new Nominal("RUB", amount("100")),
                TRADE_DAY, CASH_DAY, cash("RUB", "40", CASH_DAY),
                Optional.of(new AccruedInterest(cash("RUB", "50", CASH_DAY), FeeTreatment.INCLUDED_IN_CASH)),
                Optional.of(new Fee(cash("RUB", "-30", CASH_DAY), FeeTreatment.SEPARATE))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Included accrued interest");
    }

    @Test
    void differentTradeDaysCanShareABondPurchaseDeliveryDate() {
        var account = ledger.openManualAccount(owner).accountId();
        var nominal = new Nominal("RUB", amount("1000"));
        var delivery = TRADE_DAY.plusDays(2);
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("2"), nominal, TRADE_DAY,
                delivery, cash("RUB", "-2000", delivery), Optional.empty(), Optional.empty()));
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("1"), nominal, TRADE_DAY.plusDays(1),
                delivery, cash("RUB", "-1000", delivery), Optional.empty(), Optional.empty()));

        var beforeDelivery = ledger.bondPosition(owner, account, instrument, delivery.minusDays(1));
        assertThat(beforeDelivery.quantity()).isEqualByComparingTo("3");
        assertThat(beforeDelivery.settledQuantity()).isZero();
        assertBondOn(account, delivery, "3", "3", "1000", "-3000");
        assertThatThrownBy(() -> ledger.recordBondTrade(owner, account, new BondTrade(false, instrument,
                amount("1"), nominal, delivery, delivery, cash("RUB", "1000", delivery), Optional.empty(), Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("settlement history");
        assertBondOn(account, delivery, "3", "3", "1000", "-3000");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void bondTradeRejectsNonPositiveInstrumentId(long invalidId) {
        assertThatThrownBy(() -> new BondTrade(true, invalidId, amount("1"), new Nominal("RUB", amount("100")),
                TRADE_DAY, CASH_DAY, cash("RUB", "-100", CASH_DAY), Optional.empty(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("instrument");
    }

    @ParameterizedTest
    @ValueSource(strings = {"nominal", "cash", "interest", "fee"})
    void bondTradeRequiresExplicitFields(String missing) {
        assertThatThrownBy(() -> new BondTrade(true, instrument, amount("1"),
                missing.equals("nominal") ? null : new Nominal("RUB", amount("100")), TRADE_DAY, CASH_DAY,
                missing.equals("cash") ? null : cash("RUB", "-100", CASH_DAY),
                missing.equals("interest") ? null : Optional.empty(), missing.equals("fee") ? null : Optional.empty()))
                .isInstanceOf(NullPointerException.class).hasMessageContaining(switch (missing) {
                    case "nominal" -> "requires a nominal";
                    case "cash" -> "requires cash";
                    case "interest" -> "Accrued interest presence";
                    default -> "Fee presence";
                });
    }

    @Test
    void fullBondSaleStopsAssertingTheOldNominal() {
        var account = ledger.openManualAccount(owner).accountId();
        var sale = recordFullBondExit(account);
        var beforeDelivery = ledger.bondPosition(owner, account, instrument, sale);
        assertThat(beforeDelivery.quantity()).isZero();
        assertThat(beforeDelivery.settledQuantity()).isEqualByComparingTo("3");
        assertThat(beforeDelivery.nominal()).isEmpty();
        var afterDelivery = ledger.bondPosition(owner, account, instrument, sale.plusDays(2));
        assertThat(afterDelivery.quantity()).isZero();
        assertThat(afterDelivery.settledQuantity()).isZero();
        assertThat(afterDelivery.nominal()).isEmpty();
    }

    @Test
    void bondCanBeRepurchasedAtNewNominalAfterFullSale() {
        var account = ledger.openManualAccount(owner).accountId();
        var sale = recordFullBondExit(account);
        var rebuy = sale.plusDays(30);
        var nominal = new Nominal("RUB", amount("666.67"));

        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("2"), nominal, rebuy,
                rebuy.plusDays(1), cash("RUB", "-1200", rebuy.plusDays(2)), Optional.empty(), Optional.empty()));

        assertBondOn(account, sale.minusDays(1), "3", "3", "1000", "-3000");
        assertBondOn(account, rebuy, "2", "0", "666.67", "-300");
        assertBondOn(account, rebuy.plusDays(2), "2", "2", "666.67", "-1500");
    }

    private LocalDate recordFullBondExit(UUID account) {
        var nominal = new Nominal("RUB", amount("1000"));
        var sale = TRADE_DAY.plusDays(10);
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("3"), nominal, TRADE_DAY,
                TRADE_DAY.plusDays(1), cash("RUB", "-3000", CASH_DAY), Optional.empty(), Optional.empty()));
        ledger.recordBondTrade(owner, account, new BondTrade(false, instrument, amount("3"), nominal, sale,
                sale.plusDays(1), cash("RUB", "2700", sale.plusDays(1)), Optional.empty(), Optional.empty()));
        return sale;
    }

    @Test
    void bondCycleSeparatesDeliveryNominalAndCashDates() {
        var account = ledger.openManualAccount(owner).accountId();
        var opened = LocalDate.of(2026, 1, 5);
        var trade = LocalDate.of(2026, 1, 7);
        var delivery = LocalDate.of(2026, 1, 8);
        var tradeCash = LocalDate.of(2026, 1, 9);
        var coupon = LocalDate.of(2026, 2, 6);
        var amortization = LocalDate.of(2026, 3, 2);
        var firstReceipt = LocalDate.of(2026, 3, 3);
        var redemption = LocalDate.of(2026, 4, 8);
        var finalDelivery = LocalDate.of(2026, 4, 9);
        var finalReceipt = LocalDate.of(2026, 4, 10);
        var initial = new Nominal("RUB", amount("1000"));
        var remaining = new Nominal("RUB", amount("666.67"));
        ledger.recordDeposit(owner, account, cash("RUB", "4000", opened));
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("3"), initial, trade, delivery,
                cash("RUB", "-2954.535", tradeCash), Optional.of(new AccruedInterest(cash("RUB", "-37.035", tradeCash),
                        FeeTreatment.INCLUDED_IN_CASH)), Optional.of(new Fee(cash("RUB", "-1.23", tradeCash), FeeTreatment.SEPARATE))));
        ledger.recordStandaloneCash(owner, account, StandaloneCashKind.COUPON, cash("RUB", "99.999", coupon));
        var partial = ledger.recordBondAmortization(owner, account, instrument, amortization, initial, remaining);
        assertCashOn(account, firstReceipt, "1144.234");
        ledger.recordBondPrincipalCash(owner, account, partial, cash("RUB", "999.99", firstReceipt));
        var finalEffect = ledger.recordBondRedemption(owner, account, instrument, redemption, finalDelivery, remaining, amount("3"));
        assertCashOn(account, finalReceipt, "2144.224");
        ledger.recordBondPrincipalCash(owner, account, finalEffect, cash("RUB", "2000.01", finalReceipt));
        assertBondOn(account, trade, "3", "0", "1000", "4000");
        assertBondOn(account, delivery, "3", "3", "1000", "4000");
        assertBondOn(account, tradeCash, "3", "3", "1000", "1044.235");
        assertBondOn(account, coupon, "3", "3", "1000", "1144.234");
        assertBondOn(account, amortization, "3", "3", "666.67", "1144.234");
        assertBondOn(account, firstReceipt, "3", "3", "666.67", "2144.224");
        assertBondOn(account, redemption, "0", "3", "0", "2144.224");
        assertBondOn(account, finalDelivery, "0", "0", "0", "2144.224");
        assertBondOn(account, finalReceipt, "0", "0", "0", "4144.234");
        var lateBuy = finalReceipt.plusDays(1);
        assertThatThrownBy(() -> ledger.recordBondTrade(owner, account, new BondTrade(true, instrument,
                amount("1"), initial, lateBuy, lateBuy, cash("RUB", "-1000", lateBuy), Optional.empty(), Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nominal");
        assertCashOn(account, lateBuy, "4144.234");
        assertThat(ledger.position(owner, account, instrument).basis()).isEmpty();
        assertThatThrownBy(() -> ledger.recordBondPrincipalCash(owner, account, finalEffect, cash("RUB", "2000.01", finalReceipt)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already recorded");
        assertCashOn(account, finalReceipt, "4144.234");
    }

    private void assertBondOn(UUID account, LocalDate day, String quantity, String settled, String nominal, String balance) {
        var asOf = ledger.bondPosition(owner, account, instrument, day);
        assertThat(asOf.quantity()).as("economic quantity at %s", day).isEqualByComparingTo(quantity);
        assertThat(asOf.settledQuantity()).as("settled quantity at %s", day).isEqualByComparingTo(settled);
        assertThat(asOf.nominal()).contains(new Nominal("RUB", amount(nominal)));
        assertCashOn(account, day, balance);
    }

    private void assertCashOn(UUID account, LocalDate day, String balance) {
        assertThat(ledger.cashTotals(owner, account, day)).as("cash at %s", day).containsOnlyKeys("RUB");
        assertThat(ledger.cashTotals(owner, account, day).get("RUB")).isEqualByComparingTo(balance);
    }

    @Test
    void attachingPrincipalEvidenceDoesNotRebookKnownCash() {
        var account = ledger.openManualAccount(owner).accountId();
        var nominal = new Nominal("RUB", amount("1000"));
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("3"), nominal, TRADE_DAY,
                TRADE_DAY.plusDays(1), cash("RUB", "-3000", CASH_DAY), Optional.empty(), Optional.empty()));
        var cashId = ledger.recordStandaloneCash(owner, account, StandaloneCashKind.BOND_PRINCIPAL_CREDIT,
                cash("RUB", "950", CASH_DAY.plusDays(8)));
        var effect = ledger.recordBondAmortization(owner, account, instrument, CASH_DAY.plusDays(7), nominal,
                new Nominal("RUB", amount("666.67")));
        assertCashOn(account, CASH_DAY.plusDays(8), "-2050");
        var anotherAccount = ledger.openManualAccount(owner).accountId();
        var otherReceipt = ledger.recordStandaloneCash(owner, anotherAccount, StandaloneCashKind.BOND_PRINCIPAL_CREDIT,
                cash("RUB", "950", CASH_DAY.plusDays(8)));
        assertThatThrownBy(() -> ledger.linkBondPrincipalCash(owner, account, effect, otherReceipt))
                .isInstanceOf(NoSuchElementException.class).hasMessageContaining("owned account");
        long other = newOwner();
        assertThatThrownBy(() -> ledger.linkBondPrincipalCash(other, account, effect, cashId))
                .isInstanceOf(NoSuchElementException.class);
        ledger.linkBondPrincipalCash(owner, account, effect, cashId);
        assertThat(jdbc.sql("SELECT cash_operation_id FROM ledger_bond_principal_cash WHERE effect_id = :effect")
                .param("effect", effect).query(UUID.class).single()).isEqualTo(cashId);
        assertCashOn(account, CASH_DAY.plusDays(8), "-2050");
        assertThat(ledger.bondPosition(owner, account, instrument, CASH_DAY.plusDays(8)).quantity()).isEqualByComparingTo("3");
    }

    @Test
    void separateAccruedInterestFromBondSaleMovesCashOnItsOwnDate() {
        var account = ledger.openManualAccount(owner).accountId();
        var nominal = new Nominal("RUB", amount("1000"));
        var sell = TRADE_DAY.plusDays(5);
        var sellCash = sell.plusDays(2);
        var interestCash = sellCash.plusDays(1);
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, amount("3"), nominal, TRADE_DAY,
                TRADE_DAY.plusDays(1), cash("RUB", "-3000", CASH_DAY), Optional.empty(), Optional.empty()));
        ledger.recordBondTrade(owner, account, new BondTrade(false, instrument, amount("1"), nominal, sell,
                sell.plusDays(1), cash("RUB", "1000", sellCash),
                Optional.of(new AccruedInterest(cash("RUB", "0.125", interestCash), FeeTreatment.SEPARATE)), Optional.empty()));
        assertBondOn(account, sell, "2", "3", "1000", "-3000");
        assertBondOn(account, sellCash, "2", "2", "1000", "-2000");
        assertBondOn(account, interestCash, "2", "2", "1000", "-1999.875");
        assertThat(ledger.position(owner, account, instrument).basis()).isEmpty();
    }

    @Test
    void conflictingBondEffectsAndMixedTradePathsDoNotMutateTheLedger() {
        var account = ledger.openManualAccount(owner);
        var nominal = new Nominal("RUB", amount("1000"));
        var bond = new BondTrade(true, instrument, amount("3"), nominal, TRADE_DAY,
                TRADE_DAY.plusDays(1), cash("RUB", "-3000", CASH_DAY), Optional.empty(), Optional.empty());
        ledger.recordBondTrade(owner, account.accountId(), bond);
        var date = CASH_DAY.plusDays(7);
        assertThatThrownBy(() -> ledger.recordBondAmortization(owner, account.accountId(), instrument, date,
                new Nominal("RUB", amount("900")), new Nominal("RUB", amount("666.67"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("confirmed holding, nominal");
        assertThatThrownBy(() -> ledger.recordBondRedemption(owner, account.accountId(), instrument, date,
                date.plusDays(1), nominal, amount("2")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exactly the confirmed holding");
        assertThatThrownBy(() -> ledger.recordBondTrade(owner, account.accountId(), bond))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("require replay");
        assertThatThrownBy(() -> ledger.recordPurchase(owner, account.accountId(),
                purchase(instrument, cash("RUB", "-60", CASH_DAY), Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bond history");
        assertThat(operationCount(account.ledgerId())).isOne();
        assertBondOn(account.accountId(), date, "3", "3", "1000", "-3000");
        var ordinary = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, ordinary.accountId(), purchase(instrument, cash("RUB", "-60", CASH_DAY), Optional.empty()));
        assertThatThrownBy(() -> ledger.recordBondTrade(owner, ordinary.accountId(), bond))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ordinary trades");
        assertThat(operationCount(ordinary.ledgerId())).isOne();
    }

    @Test
    void confirmedCashFactsNeedNoTradeOrTaxAttribution() {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-60", CASH_DAY), Optional.empty()));
        var before = ledger.position(owner, account.accountId(), instrument);
        ledger.recordDividend(owner, account.accountId(), cash("RUB", "8.123456789", CASH_DAY.plusDays(1)));
        assertStandaloneCash(account.accountId(), StandaloneCashKind.TAX_PAYMENT, cash("RUB", "-1.20", CASH_DAY.plusDays(2)));
        assertStandaloneCash(account.accountId(), StandaloneCashKind.TAX_REFUND, cash("RUB", "0.30", CASH_DAY.plusDays(3)));
        assertStandaloneCash(account.accountId(), StandaloneCashKind.ACCOUNT_FEE, cash("USD", "-0.000000001", CASH_DAY.plusDays(4)));
        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyInAnyOrderEntriesOf(
                java.util.Map.of("RUB", amount("-52.776543211"), "USD", amount("-0.000000001")));
        assertStandaloneCash(account.accountId(), StandaloneCashKind.COUPON, cash("USD", "2.50", CASH_DAY.plusDays(5)));
        assertThat(ledger.cashTotals(owner, account.accountId())).containsExactlyInAnyOrderEntriesOf(
                java.util.Map.of("RUB", amount("-52.776543211"), "USD", amount("2.499999999")));
        assertThat(ledger.position(owner, account.accountId(), instrument)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COUPON", "ACCOUNT_FEE", "TAX_PAYMENT", "TAX_REFUND"})
    void standaloneCashRejectsWrongDirectionAndOtherOwner(String kindName) {
        var kind = StandaloneCashKind.valueOf(kindName);
        var account = ledger.openManualAccount(owner);
        var valid = cash("RUB", kind == StandaloneCashKind.COUPON || kind == StandaloneCashKind.TAX_REFUND ? "1" : "-1", CASH_DAY);
        var invalid = new Cash(valid.currency(), valid.amount().negate(), valid.date());
        assertThatThrownBy(() -> ledger.recordStandaloneCash(owner, account.accountId(), kind, invalid))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("direction");
        long other = newOwner();
        assertThatThrownBy(() -> ledger.recordStandaloneCash(other, account.accountId(), kind, valid))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(operationCount(account.ledgerId())).isZero();
        assertThat(ledger.cashTotals(owner, account.accountId())).isEmpty();
    }

    private void assertStandaloneCash(UUID account, StandaloneCashKind kind, Cash cash) {
        UUID operation = ledger.recordStandaloneCash(owner, account, kind, cash);
        assertPostedCashOnly(operation, kind.name(), cash);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_dividend_tax WHERE operation_id = :id")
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
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("1");
    }

    @Autowired private PlatformTransactionManager transactionManager;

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
        var write = new TransactionTemplate(transactionManager);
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
    void legacyIncludedFeeCannotProduceNegativeAcquisitionCost() {
        var account = ledger.openManualAccount(owner);
        UUID operation = ledger.recordPurchase(owner, account.accountId(),
                purchase(instrument, cash("RUB", "-100", CASH_DAY), Optional.empty()));
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.sql("ALTER TABLE ledger_fee DISABLE TRIGGER ledger_fee_matches_trade_cash").update();
            jdbc.sql("""
                    INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                    VALUES (:op, 'RUB', -101, :day, 'INCLUDED_IN_CASH')
                    """).param("op", operation).param("day", CASH_DAY).update();
            jdbc.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
            jdbc.sql("ALTER TABLE ledger_fee ENABLE TRIGGER ledger_fee_matches_trade_cash").update();
            status.setRollbackOnly();
            assertThatThrownBy(() -> ledger.position(owner, account.accountId(), instrument))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Included fee exceeds purchase cash");
        });
    }

    @Test
    void rejectsSecondSaleFromAnOlderRepeatableReadSnapshot() throws Exception {
        var account = ledger.openManualAccount(owner);
        ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash("RUB", "-90", CASH_DAY),
                Optional.empty()));
        var snapshots = new CountDownLatch(2);
        java.util.concurrent.Callable<Boolean> sell = () -> {
            var outer = new TransactionTemplate(transactionManager);
            outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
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
            } catch (IllegalArgumentException | ConcurrencyFailureException rejected) {
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(sell);
            var second = pool.submit(sell);
            var outcomes = List.of(first.get(25, TimeUnit.SECONDS), second.get(25, TimeUnit.SECONDS));
            var persistedSales = jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id = :ledger AND kind = 'SELL'")
                    .param("ledger", account.ledgerId()).query(Long.class).single();
            assertThat(outcomes).as("concurrent repeatable-read outcomes, committed sales=%s", persistedSales)
                    .containsExactlyInAnyOrder(true, false);
            assertThat(persistedSales).isOne();
            assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("1");
        }
    }

    @Test
    void concurrentBondSalesFromRepeatableReadSnapshotsDoNotOversell() throws Exception {
        var account = ledger.openManualAccount(owner);
        var nominal = new Nominal("RUB", amount("100"));
        ledger.recordBondTrade(owner, account.accountId(), new BondTrade(true, instrument, amount("3"), nominal,
                TRADE_DAY, TRADE_DAY.plusDays(1), cash("RUB", "-300", CASH_DAY), Optional.empty(), Optional.empty()));
        var sale = TRADE_DAY.plusDays(3);
        var trade = new BondTrade(false, instrument, amount("2"), nominal, sale, sale.plusDays(1),
                cash("RUB", "220", sale.plusDays(1)), Optional.empty(), Optional.empty());

        Runnable initialSnapshot = () -> assertThat(ledger.bondPosition(owner, account.accountId(), instrument, sale)
                .quantity()).isEqualByComparingTo("3");
        Runnable write = () -> ledger.recordBondTrade(owner, account.accountId(), trade);
        raceLedgerWrites(initialSnapshot, write, write, "same-day bond effects");

        assertThat(operationCount(account.ledgerId())).isEqualTo(2);
        assertBondOn(account.accountId(), sale.plusDays(1), "1", "1", "100", "-80");
    }

    @Test
    void concurrentBondPrincipalCreditsFromRepeatableReadSnapshotsPostOnce() throws Exception {
        var account = ledger.openManualAccount(owner);
        var nominal = new Nominal("RUB", amount("100"));
        ledger.recordBondTrade(owner, account.accountId(), new BondTrade(true, instrument, amount("3"), nominal,
                TRADE_DAY, TRADE_DAY.plusDays(1), cash("RUB", "-300", CASH_DAY), Optional.empty(), Optional.empty()));
        var day = TRADE_DAY.plusDays(5);
        var amortization = ledger.recordBondAmortization(owner, account.accountId(), instrument, day, nominal,
                new Nominal("RUB", amount("70")));
        var receipt = cash("RUB", "90", day.plusDays(1));
        Runnable initialSnapshot = () -> assertCashOn(account.accountId(), receipt.date(), "-300");
        Runnable write = () -> ledger.recordBondPrincipalCash(owner, account.accountId(), amortization, receipt);
        raceLedgerWrites(initialSnapshot, write, write, "already recorded");

        assertThat(operationCount(account.ledgerId())).isEqualTo(3);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ledger_bond_principal_cash p JOIN ledger_operation o ON o.id = p.cash_operation_id
                WHERE p.effect_id = :effect AND o.kind = 'BOND_PRINCIPAL_CREDIT' AND o.ledger_id = :ledger
                """).param("effect", amortization).param("ledger", account.ledgerId()).query(Long.class).single()).isOne();
        assertCashOn(account.accountId(), receipt.date(), "-210");
    }

    @Test
    void concurrentOrdinaryAndBondPurchasesCannotShareNewLedgerHistory() throws Exception {
        var account = ledger.openManualAccount(owner);
        var cash = cash("RUB", "-300", CASH_DAY);
        var trade = new BondTrade(true, instrument, amount("3"), new Nominal("RUB", amount("100")), TRADE_DAY,
                TRADE_DAY.plusDays(1), cash, Optional.empty(), Optional.empty());
        Runnable initialSnapshot = () -> {
            assertThat(operationCount(account.ledgerId())).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM ledger_trade_write_guard WHERE ledger_id = :ledger")
                    .param("ledger", account.ledgerId()).query(Long.class).single()).isZero();
        };
        raceLedgerWrites(initialSnapshot,
                () -> ledger.recordPurchase(owner, account.accountId(), purchase(instrument, cash, Optional.empty())),
                () -> ledger.recordBondTrade(owner, account.accountId(), trade), "cannot share an instrument history");

        assertThat(operationCount(account.ledgerId())).isOne();
        assertThat(jdbc.sql("""
                SELECT kind FROM ledger_operation WHERE ledger_id = :ledger
                """).param("ledger", account.ledgerId()).query(String.class).single()).isIn("BUY", "BOND_EVENT");
        assertThat(ledger.position(owner, account.accountId(), instrument).quantity()).isEqualByComparingTo("3");
        assertCashOn(account.accountId(), CASH_DAY, "-300");
    }

    private void raceLedgerWrites(Runnable initialSnapshot, Runnable first, Runnable second, String rejection) throws Exception {
        var snapshots = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> tryLedgerWrite(initialSnapshot, first, rejection, snapshots));
            var right = pool.submit(() -> tryLedgerWrite(initialSnapshot, second, rejection, snapshots));
            assertThat(List.of(left.get(25, TimeUnit.SECONDS), right.get(25, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    private boolean tryLedgerWrite(Runnable initialSnapshot, Runnable write, String rejection, CountDownLatch snapshots) {
        var outer = new TransactionTemplate(transactionManager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        try {
            outer.executeWithoutResult(status -> {
                assertThat(jdbc.sql("SHOW transaction_isolation").query(String.class).single()).isEqualTo("repeatable read");
                initialSnapshot.run();
                snapshots.countDown();
                try {
                    assertThat(snapshots.await(15, TimeUnit.SECONDS)).as("both snapshots were established").isTrue();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
                write.run();
            });
            return true;
        } catch (IllegalArgumentException error) {
            assertThat(error).hasMessageContaining(rejection);
            return false;
        } catch (ConcurrencyFailureException error) {
            assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                    sql -> assertThat(sql.getSQLState()).isEqualTo("40001"));
            return false;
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
