package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Environment;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Input;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Scope;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Component;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Evidence;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Origin;
import com.mikhail.portfolio.ledger.BrokerLedgerService.OriginMode;
import com.mikhail.portfolio.ledger.LedgerEffectTime;
import com.mikhail.portfolio.ledger.LedgerReplayService;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Account;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.PositionAdjustment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import com.mikhail.portfolio.notification.PortfolioEventPublisher;
import com.mikhail.portfolio.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED;
import static org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url="})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class LedgerAtomicityIntegrationTest {
    private static final LocalDate DAY = LocalDate.of(2026, 11, 16);
    private static final LocalDate CASH_DAY = DAY.plusDays(2);
    private static final LocalDate FEE_DAY = DAY.plusDays(3);
    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @MockitoSpyBean private JdbcClient jdbc;
    @Autowired private BrokerLedgerService broker;
    @Autowired private BrokerLedgerObservationStore observations;
    @Autowired private ManualLedgerService ledger;
    @Autowired private LedgerReplayService replay;
    @MockitoBean private PortfolioEventPublisher publisher;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private MockMvc mvc;
    @Autowired private JwtService jwt;
    private long owner;
    private long instrument;
    private String bearer;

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
        instrument = jdbc.sql("INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'Fixture', 'RUB') RETURNING id")
                .param("ticker", "A" + owner).query(Long.class).single();
        bearer = "Bearer " + jwt.issueToken(email, owner);
    }

    @Test
    void operationEvidenceNeverMixesBeforeAndAfterCancellation() throws Exception {
        var journal = brokerJournal();
        var fill = purchase(journal, "fill");
        var operation = confirm(journal, fill);
        var cancellation = cancellation(journal, fill);
        var path = base(journal.account()) + "/operations/" + operation + "/evidence";
        commitBetweenReads("FROM ledger_broker_cancellation c JOIN ledger_broker_decision", 1,
                () -> mvc.perform(get(path).header("Authorization", bearer)),
                () -> cancel(journal, fill, operation, cancellation))
                .andExpect(status().isOk()).andExpect(jsonPath("$.decisions.length()").value(1))
                .andExpect(jsonPath("$.cancellations.length()").value(0));
        mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.decisions.length()").value(2))
                .andExpect(jsonPath("$.cancellations[0].decisionId").value(cancellation.decisionId().toString()));
    }

    @Test
    void bondPositionNeverMixesOpeningWithOlderMovements() throws Exception {
        var account = ledger.openManualAccount(owner);
        var nominal = new ManualLedgerService.Nominal("RUB", bd("100"));
        var prior = ledger.bondPosition(owner, account.accountId(), instrument, CASH_DAY);
        assertThat(prior.quantity()).isZero();
        assertThat(prior.nominal()).isEmpty();
        // The first opening query checks instrument type, the second is after reading bond movements.
        var during = commitBetweenReads("coalesce(a.replacement_quantity, o.quantity) AS quantity", 2,
                () -> ledger.bondPosition(owner, account.accountId(), instrument, CASH_DAY),
                () -> transaction(ISOLATION_READ_COMMITTED).executeWithoutResult(status -> {
                    ledger.recordOpeningPosition(owner, account.accountId(), instrument, new ManualLedgerService.OpeningPosition(
                            UUID.randomUUID(), DAY.minusDays(1), bd("2"), "dated bond holdings", null, true, nominal));
                    ledger.recordBondTrade(owner, account.accountId(), new ManualLedgerService.BondTrade(true, instrument, bd("3"),
                            nominal, DAY, DAY.plusDays(1), cash("RUB", "-300", CASH_DAY), Optional.empty(), Optional.empty()));
                }));
        assertThat(during.quantity()).as("one committed snapshot, not an opening without its committed purchase").isZero();
        assertThat(during).isEqualTo(prior);
        var openingDay = ledger.bondPosition(owner, account.accountId(), instrument, DAY.minusDays(1));
        assertThat(openingDay.quantity()).isEqualByComparingTo("2");
        var after = ledger.bondPosition(owner, account.accountId(), instrument, CASH_DAY);
        assertThat(after.quantity()).isEqualByComparingTo("5");
        assertThat(after.settledQuantity()).isEqualByComparingTo("5");
        assertThat(after.nominal()).get().satisfies(n -> assertThat(n.amount()).isEqualByComparingTo("100"));
        assertThat(decimalText(ledger.cashTotals(owner, account.accountId(), CASH_DAY))).isEqualTo(Map.of("RUB", "-300"));
    }

    @Test
    void compatibleWritesMatchBothSerialOrders() throws Exception {
        var first = compatibleFixture();
        adjust(first);
        confirm(first.journal(), first.deposit());
        var second = compatibleFixture();
        confirm(second.journal(), second.deposit());
        adjust(second);
        var control = brokerState(first.journal());
        assertThat(brokerState(second.journal())).isEqualTo(control);
        assertThat(control.positions().get(0).position()).isNull();
        assertThat(control.positions().get(1).position().quantity()).isEqualByComparingTo("4");
        assertThat(control.positions().get(1).status()).isEqualTo("MANUAL_ADJUSTMENT");
        assertThat(control.cash()).containsExactly(Map.of(), Map.of("USD", "7"),
                Map.of("USD", "7", "RUB", "-30"), Map.of("USD", "7", "RUB", "-30"));

        var concurrent = compatibleFixture();
        var results = race(ISOLATION_READ_COMMITTED, () -> assertUnadjusted(concurrent),
                () -> adjust(concurrent), () -> confirm(concurrent.journal(), concurrent.deposit()));
        assertThat(results.left().value()).isEqualTo(concurrent.adjustment().commandId());
        assertThat(results.right().value()).isNotNull();
        assertThat(brokerState(concurrent.journal())).isEqualTo(control);
        assertThat(ledger.positionEvents(owner, concurrent.journal().account().accountId(), instrument).adjustments())
                .singleElement().satisfies(a -> {
                    assertThat(a.id()).isEqualTo(concurrent.adjustment().commandId());
                    assertThat(a.targetId()).isEqualTo(concurrent.operation());
                });
        assertThat(broker.reviewDetails(owner, concurrent.journal().account().accountId(),
                concurrent.deposit().evidence().decisionId())).get()
                .satisfies(d -> assertThat(d.operationId()).isEqualTo(results.right().value()));
        verifyNoInteractions(publisher);
    }

    @Test
    void staleAdjustmentAndBrokerCancellationMatchASerialOrder() throws Exception {
        var manualFirst = competingFixture();
        adjust(manualFirst);
        cancel(manualFirst);
        var conflict = brokerState(manualFirst.journal());
        assertThat(conflict.positions().get(1).quantityStatus()).isEqualTo(ManualLedgerService.QuantityStatus.CONFLICT);
        assertThat(conflict.positions().get(1).position()).isNull();

        var brokerFirst = competingFixture();
        cancel(brokerFirst);
        assertCancelledBasisRejected(brokerFirst);
        var cancelled = brokerState(brokerFirst.journal());
        assertThat(cancelled.positions().get(1).quantityStatus()).isEqualTo(ManualLedgerService.QuantityStatus.PARTIAL_HISTORY);
        assertThat(cancelled.positions().get(1).position()).isNull();
        assertThat(conflict.cash()).isEqualTo(cancelled.cash()).containsExactly(Map.of(), Map.of("USD", "7"),
                Map.of("USD", "7", "RUB", "-30"), Map.of("USD", "7", "RUB", "-30"));

        for (boolean manualWins : List.of(true, false)) {
            var concurrent = competingFixture();
            var entered = new CountDownLatch(1);
            var results = race(ISOLATION_REPEATABLE_READ, () -> assertUnadjusted(concurrent), () -> {
                var accepted = manualWins ? adjust(concurrent) : cancel(concurrent);
                entered.countDown();
                return accepted;
            }, () -> {
                await(entered, "first writer completed its write path on the same ledger");
                return manualWins ? cancel(concurrent) : adjust(concurrent);
            });
            assertThat(results.left().serializedOut()).isFalse();
            assertThat(results.right().serializedOut()).isTrue();
            if (manualWins) {
                assertThat(results.left().value()).isEqualTo(concurrent.adjustment().commandId());
                var beforeRetry = brokerState(concurrent.journal());
                assertThat(beforeRetry.counts().cancellations()).isZero();
                assertThat(beforeRetry.positions().get(1).status()).isEqualTo("MANUAL_ADJUSTMENT");
                assertThat(cancel(concurrent)).isEqualTo(concurrent.cancellation().decisionId());
            } else {
                assertThat(results.left().value()).isEqualTo(concurrent.cancellation().decisionId());
                assertThat(brokerState(concurrent.journal())).isEqualTo(cancelled);
                assertCancelledBasisRejected(concurrent);
            }
            var finalState = brokerState(concurrent.journal());
            assertThat(finalState).isEqualTo(manualWins ? conflict : cancelled);
            assertThat(cancel(concurrent)).isEqualTo(concurrent.cancellation().decisionId());
            assertThat(brokerState(concurrent.journal())).isEqualTo(finalState);
            assertThat(observations.find(owner, concurrent.journal().account().accountId(),
                    concurrent.cancellation().observationId())).get().satisfies(o -> assertThat(o.input().sourceStatus()).isEqualTo("CANCELLED"));
            assertThat(broker.operationEvidence(owner, concurrent.journal().account().accountId(), concurrent.operation()))
                    .get().satisfies(o -> assertThat(o.cancellations()).singleElement().satisfies(c -> {
                        assertThat(c.decisionId()).isEqualTo(concurrent.cancellation().decisionId());
                        assertThat(c.targetObservationId()).isEqualTo(concurrent.fill().evidence().observationId());
                    }));
        }
        verifyNoInteractions(publisher);
    }

    @Test
    void firstGuardWriteSerializesOnlyItsOwnJournal() throws Exception {
        var journal = brokerJournal();
        var a = deposit(journal, "one");
        var b = deposit(journal, "two");
        var result = race(ISOLATION_REPEATABLE_READ, () -> assertThat(guardRows(journal)).isZero(),
                () -> confirm(journal, a), () -> confirm(journal, b));
        assertThat(List.of(result.left().serializedOut(), result.right().serializedOut())).containsExactlyInAnyOrder(true, false);
        assertThat(guardRows(journal)).isOne();
        assertThat(counts(journal.account()).operations()).isOne();
        var retried = confirm(journal, result.left().serializedOut() ? a : b);
        assertThat(retried).isNotEqualTo(result.left().serializedOut() ? result.right().value() : result.left().value());
        assertThat(broker.confirmedCash(owner, journal.account().accountId(), DAY.plusDays(1)))
                .containsOnlyKeys("USD").hasEntrySatisfying("USD", n -> assertThat(n).isEqualByComparingTo("14"));

        var heldJournal = brokerJournal();
        var independent = brokerJournal();
        var heldDeposit = deposit(heldJournal, "held");
        var independentDeposit = deposit(independent, "independent");
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var held = workers.submit(() -> transaction(ISOLATION_READ_COMMITTED).execute(status -> {
                var operation = confirm(heldJournal, heldDeposit);
                written.countDown();
                await(release, "release journal A");
                return operation;
            }));
            try {
                await(written, "journal A holds its uncommitted guard write");
                assertThat(counts(heldJournal.account()).operations()).isZero();
                assertThat(workers.submit(() -> confirm(independent, independentDeposit)).get(8, TimeUnit.SECONDS)).isNotNull();
                assertThat(counts(independent.account()).operations()).isOne();
            } finally {
                release.countDown();
            }
            assertThat(held.get(15, TimeUnit.SECONDS)).isNotNull();
        }
        assertThat(counts(heldJournal.account()).operations()).isOne();
        for (var committed : List.of(heldJournal, independent)) {
            assertThat(guardRows(committed)).isOne();
            assertThat(broker.confirmedCash(owner, committed.account().accountId(), DAY.plusDays(1)))
                    .containsOnlyKeys("USD").hasEntrySatisfying("USD", n -> assertThat(n).isEqualByComparingTo("7"));
        }
    }

    @Test
    void concurrentManualVersionsHaveExactlyOneWinner() throws Exception {
        var account = ledger.openManualAccount(owner);
        var root = ledger.recordPurchase(owner, account.accountId(), manualPurchase());
        ledger.recordDeposit(owner, account.accountId(), cash("USD", "7", DAY));
        var left = new Revision(UUID.randomUUID(), "4", "-40", "-2");
        var right = new Revision(UUID.randomUUID(), "5", "-50", "-3");
        var result = race(ISOLATION_READ_COMMITTED, () -> assertThat(replay.history(owner, account.accountId(), root).revisions()).isEmpty(),
                () -> revise(account, root, left), () -> revise(account, root, right), code -> code == 409);
        assertThat(List.of(result.left().value(), result.right().value())).containsExactlyInAnyOrder(200, 409);
        var winner = result.left().value() == 200 ? left : right;
        var loser = result.left().value() == 200 ? right : left;
        var history = replay.history(owner, account.accountId(), root);
        assertThat(history.originalVersionId()).isEqualTo(root);
        assertThat(history.revisions()).singleElement().satisfies(version -> {
            assertThat(version.versionId()).isEqualTo(winner.id()).isNotEqualTo(loser.id());
            assertThat(version.previousVersionId()).isEqualTo(root);
            var operation = version.replacementFactId();
            assertThat(jdbc.sql("SELECT quantity FROM ledger_instrument_movement WHERE operation_id = :operation")
                    .param("operation", operation).query(BigDecimal.class).single()).isEqualByComparingTo(winner.quantity());
            assertThat(jdbc.sql("SELECT amount FROM ledger_cash_movement WHERE operation_id = :operation")
                    .param("operation", operation).query(BigDecimal.class).single()).isEqualByComparingTo(winner.cash());
            assertThat(jdbc.sql("SELECT amount FROM ledger_fee WHERE operation_id = :operation")
                    .param("operation", operation).query(BigDecimal.class).single()).isEqualByComparingTo(winner.fee());
        });
        var persisted = counts(account);
        assertThat(persisted).isEqualTo(new Counts(3, 3, 2, 1, 1, 0, 0, 0, 0, 0, 0, 0));
        assertThat(revise(account, root, winner)).isEqualTo(200);
        assertThat(revise(account, root, new Revision(winner.id(), loser.quantity(), loser.cash(), loser.fee()))).isEqualTo(409);
        assertThat(counts(account)).isEqualTo(persisted);
        assertThat(replay.history(owner, account.accountId(), root)).isEqualTo(history);
        var total = bd(winner.cash()).add(bd(winner.fee()));
        assertManualSlice(account, DAY, "0", null, Map.of("USD", "7"));
        assertManualSlice(account, DAY.plusDays(1), winner.quantity(), total.negate().toPlainString(), Map.of("USD", "7"));
        assertManualSlice(account, CASH_DAY, winner.quantity(), total.negate().toPlainString(), Map.of("USD", "7", "RUB", winner.cash()));
        assertManualSlice(account, FEE_DAY, winner.quantity(), total.negate().toPlainString(), Map.of("USD", "7", "RUB", total.toPlainString()));
        verifyNoInteractions(publisher);
    }

    @Test
    void concurrentExactBrokerReplayKeepsIndependentFacts() throws Exception {
        var journal = brokerJournal();
        var known = confirm(journal, purchase(journal, "independent fill"));
        var evidence = observe(journal, new ExternalRef("CASH_MOVEMENT", "historical dividend"), "BOOKED",
                Optional.of(new OriginalPayment("USD", "7")));
        var command = new Confirmation(evidence, new BrokerLedgerService.Dividend(cash("USD", "7", DAY.plusDays(1)), Optional.empty()),
                List.of(new Origin(Component.CASH, evidence.observationId(), OriginMode.OBSERVED, "payment", null, null)));
        var result = race(ISOLATION_READ_COMMITTED, () -> assertThat(counts(journal.account()).operations()).isOne(),
                () -> confirm(journal, command), () -> confirm(journal, command));
        assertThat(result.left().value()).isNotNull().isEqualTo(result.right().value()).isNotEqualTo(known);
        assertThat(counts(journal.account())).isEqualTo(new Counts(2, 2, 1, 0, 0, 2, 2, 3, 2, 0, 0, 0));
        assertThat(broker.operationEvidence(owner, journal.account().accountId(), result.left().value())).get()
                .satisfies(e -> assertThat(e.decisions()).singleElement()
                        .satisfies(d -> assertThat(d.evidence().decisionId()).isEqualTo(command.evidence().decisionId())));
        var view = brokerState(journal);
        assertThat(view.cash()).containsExactly(Map.of(), Map.of("USD", "7"),
                Map.of("USD", "7", "RUB", "-30"), Map.of("USD", "7", "RUB", "-30"));
        assertThat(view.positions().get(1).position().basis().orElseThrow().totalCost().orElseThrow().numerator())
                .isEqualTo(BigInteger.valueOf(30));
        verifyNoInteractions(publisher);
    }

    @Test
    void invalidReplacementRollsBackItsCompleteWrite() throws Exception {
        var account = ledger.openManualAccount(owner);
        var root = ledger.recordPurchase(owner, account.accountId(), manualPurchase());
        ledger.recordDeposit(owner, account.accountId(), cash("USD", "7", DAY));
        ledger.recordSale(owner, account.accountId(), new Sale(instrument, bd("2"), bd("13"), "RUB", DAY.plusDays(4),
                cash("RUB", "26", DAY.plusDays(5)), Optional.empty()));
        var original = counts(account);
        var end = DAY.plusDays(5);
        assertManualSlice(account, CASH_DAY, "3", "30", Map.of("USD", "7", "RUB", "-30"));
        assertManualSlice(account, end, "1", "10", Map.of("USD", "7", "RUB", "-4"));
        var command = UUID.randomUUID();
        var inspectedBeforeReplay = new AtomicBoolean();
        doAnswer(call -> {
            if (inspectedBeforeReplay.compareAndSet(false, true)) {
                assertThat(counts(account)).isEqualTo(new Counts(4, 4, 3, 1, 1, 0, 0, 0, 0, 0, 0, 0));
                assertThat(replay.history(owner, account.accountId(), root).revisions()).singleElement()
                        .satisfies(version -> assertThat(version.versionId()).isEqualTo(command));
            }
            return call.callRealMethod();
        }).when(jdbc).sql(contains("SELECT op.kind, movement.trade_date"));
        assertThatThrownBy(() -> replay.revise(owner, account.accountId(), root, command, root, "correct execution",
                new LedgerReplayService.Replacement(bd("1"), bd("10"), "RUB", DAY.plusDays(1), cash("RUB", "-10", CASH_DAY),
                        new Fee(cash("RUB", "-2", FEE_DAY), FeeTreatment.SEPARATE))))
                .isInstanceOf(LedgerReplayService.RevisionConflict.class);
        assertThat(inspectedBeforeReplay).isTrue();
        assertThat(counts(account)).isEqualTo(original);
        assertThat(replay.history(owner, account.accountId(), root).revisions()).isEmpty();
        assertManualSlice(account, CASH_DAY, "3", "30", Map.of("USD", "7", "RUB", "-30"));
        assertManualSlice(account, end, "1", "10", Map.of("USD", "7", "RUB", "-4"));
        var fixed = new Revision(command, "4", "-40", "-2");
        assertThat(revise(account, root, fixed)).isEqualTo(200);
        assertThat(revise(account, root, fixed)).isEqualTo(200);
        assertThat(counts(account)).isEqualTo(new Counts(4, 4, 3, 1, 1, 0, 0, 0, 0, 0, 0, 0));
        assertManualSlice(account, DAY, "0", null, Map.of("USD", "7"));
        assertManualSlice(account, FEE_DAY, "4", "42", Map.of("USD", "7", "RUB", "-42"));
        assertManualSlice(account, end, "2", "21", Map.of("USD", "7", "RUB", "-16"));
        verifyNoInteractions(publisher);
    }

    @Test
    void brokerFailureAfterPostingsLeavesOnlyRawObservation() throws Exception {
        var journal = brokerJournal();
        confirm(journal, deposit(journal, "unrelated USD"));
        var fill = purchase(journal, "raw payment for rollback");
        var existing = brokerState(journal);
        var proof = Map.of(Component.CASH, LedgerEffectTime.reportDate(LedgerEffectTime.Role.CASH_BOOKING,
                CASH_DAY.toString(), "synthetic statement day"));
        var fee = new Fee(cash("RUB", "-2", FEE_DAY), FeeTreatment.SEPARATE);
        var origins = new java.util.ArrayList<>(fill.origins());
        origins.add(new Origin(Component.FEE, fill.evidence().observationId(), OriginMode.DERIVED, "fee", "fixture:v1", "-2"));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var error = catchThrowable(() -> transaction(ISOLATION_READ_COMMITTED).executeWithoutResult(status -> {
                broker.confirm(owner, journal.account().accountId(), fill.evidence(), buyWithFee("-31", fee), origins, proof);
                assertThat(counts(journal.account())).isEqualTo(new Counts(2, 2, 1, 1, 0, 2, 2, 4, 2, 1, 0, 0));
                assertThat(broker.reviewDetails(owner, journal.account().accountId(), fill.evidence().decisionId())).isPresent();
                assertThat(unchecked(() -> executor.submit(() -> brokerState(journal)).get(8, TimeUnit.SECONDS))).isEqualTo(existing);
                // The deferred database constraint rejects the incompatible observed amount at outer commit.
            }));
            var sql = sqlCause(error);
            assertThat(sql.getSQLState()).isEqualTo("23514");
            assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo("ledger_observed_payment_matches_fact");
        }
        assertThat(brokerState(journal)).isEqualTo(existing);
        assertThat(broker.reviewDetails(owner, journal.account().accountId(), fill.evidence().decisionId())).isEmpty();
        assertThat(observations.find(owner, journal.account().accountId(), fill.evidence().observationId())).get()
                .satisfies(row -> assertThat(row.input().payment()).contains(new OriginalPayment("RUB", "-30")));
        Supplier<UUID> fixed = () -> broker.confirm(owner, journal.account().accountId(), fill.evidence(), buyWithFee("-30", fee), origins, proof);
        var accepted = fixed.get();
        assertThat(fixed.get()).isEqualTo(accepted);
        assertThat(counts(journal.account())).isEqualTo(new Counts(2, 2, 1, 1, 0, 2, 2, 4, 2, 1, 0, 0));
        var after = brokerState(journal);
        assertThat(after.cash()).containsExactly(Map.of(), Map.of("USD", "7"), Map.of("USD", "7", "RUB", "-30"),
                Map.of("USD", "7", "RUB", "-32"));
        assertThat(after.positions().get(1).position().basis().orElseThrow().totalCost().orElseThrow().numerator())
                .isEqualTo(BigInteger.valueOf(32));
        verifyNoInteractions(publisher);
    }

    private record Journal(Account account, Scope scope) {}
    private record Confirmation(Evidence evidence, BrokerLedgerService.Fact fact, List<Origin> origins) {}
    private record Competition(Journal journal, Confirmation fill, UUID operation, Confirmation deposit,
                               Evidence cancellation, PositionAdjustment adjustment) {}
    private record Counts(long operations, long cash, long instruments, long fees, long revisions, long observations,
                          long decisions, long origins, long links, long times, long cancellations, long adjustments) {}
    private record BrokerState(List<ManualLedgerService.PositionSnapshot> positions, List<Map<String, String>> cash,
                               Counts counts, List<String> decisions, List<String> adjustments) {}
    private record Revision(UUID id, String quantity, String cash, String fee) {}
    private record Attempt<T>(T value, boolean serializedOut) {}
    private record Race<T>(Attempt<T> left, Attempt<T> right) {}

    private Competition compatibleFixture() {
        var journal = brokerJournal();
        var fill = purchase(journal, "fill");
        var operation = confirm(journal, fill);
        return new Competition(journal, fill, operation, deposit(journal, "independent USD"), null,
                new PositionAdjustment(UUID.randomUUID(), operation, bd("3"), bd("4"), "correct a missing unit", "synthetic statement"));
    }

    private Competition competingFixture() {
        var sample = compatibleFixture();
        confirm(sample.journal(), sample.deposit());
        return new Competition(sample.journal(), sample.fill(), sample.operation(), sample.deposit(),
                cancellation(sample.journal(), sample.fill()), sample.adjustment());
    }

    private UUID adjust(Competition sample) {
        return ledger.adjustPosition(owner, sample.journal().account().accountId(), instrument, sample.adjustment());
    }

    private UUID cancel(Competition sample) {
        return cancel(sample.journal(), sample.fill(), sample.operation(), sample.cancellation());
    }

    private void assertCancelledBasisRejected(Competition sample) {
        var before = brokerState(sample.journal());
        assertThatThrownBy(() -> adjust(sample)).isInstanceOf(NoSuchElementException.class).hasMessage("Position fact not found");
        assertThat(brokerState(sample.journal())).isEqualTo(before);
    }

    private void assertUnadjusted(Competition sample) {
        var account = sample.journal().account();
        var position = ledger.positionSnapshot(owner, account.accountId(), instrument, DAY).position();
        assertThat(position.quantity()).isEqualByComparingTo("3");
        assertThat(position.basis().orElseThrow().totalCost().orElseThrow().numerator()).isEqualTo(BigInteger.valueOf(30));
        assertThat(ledger.positionEvents(owner, account.accountId(), instrument).adjustments()).isEmpty();
    }

    private BrokerState brokerState(Journal journal) {
        var account = journal.account();
        var positions = List.of(DAY.minusDays(1), DAY, CASH_DAY, FEE_DAY).stream()
                .map(day -> ledger.positionSnapshot(owner, account.accountId(), instrument, day)).toList();
        var cash = List.of(DAY, DAY.plusDays(1), CASH_DAY, FEE_DAY).stream()
                .map(day -> decimalText(broker.confirmedCash(owner, account.accountId(), day))).toList();
        var decisions = jdbc.sql("""
                SELECT concat(o.kind, ':', d.status, ':', obs.source_status, ':', c.component) AS history
                FROM ledger_broker_decision d JOIN ledger_operation o ON o.id = d.operation_id
                JOIN ledger_broker_observation obs ON obs.id = d.observation_id
                LEFT JOIN ledger_broker_cancellation c ON c.decision_id = d.id
                WHERE d.ledger_id = :journal ORDER BY history
                """).param("journal", account.ledgerId()).query(String.class).list();
        var adjustments = ledger.positionEvents(owner, account.accountId(), instrument).adjustments().stream()
                .map(event -> String.join(":", event.targetKind(), event.basisQuantity().toPlainString(),
                        event.quantity().toPlainString(), event.reason(), event.provenance())).toList();
        return new BrokerState(positions, cash, counts(account), decisions, adjustments);
    }

    private Counts counts(Account account) {
        return jdbc.sql("""
                WITH ops AS (SELECT id FROM ledger_operation WHERE ledger_id = :journal)
                SELECT (SELECT count(*) FROM ops),
                       (SELECT count(*) FROM ledger_cash_movement WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_instrument_movement WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_fee WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_manual_operation_revision WHERE ledger_id = :journal),
                       (SELECT count(*) FROM ledger_broker_observation WHERE ledger_id = :journal),
                       (SELECT count(*) FROM ledger_broker_decision WHERE ledger_id = :journal),
                       (SELECT count(*) FROM ledger_component_origin WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_external_link WHERE decision_id IN
                           (SELECT id FROM ledger_broker_decision WHERE ledger_id = :journal)),
                       (SELECT count(*) FROM ledger_effect_time WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_broker_cancellation WHERE operation_id IN (SELECT id FROM ops)),
                       (SELECT count(*) FROM ledger_position_adjustment WHERE ledger_id = :journal)
                """).param("journal", account.ledgerId()).query((row, i) -> new Counts(row.getLong(1), row.getLong(2), row.getLong(3),
                        row.getLong(4), row.getLong(5), row.getLong(6), row.getLong(7), row.getLong(8), row.getLong(9),
                        row.getLong(10), row.getLong(11), row.getLong(12))).single();
    }

    private long guardRows(Journal journal) {
        return jdbc.sql("SELECT count(*) FROM ledger_trade_write_guard WHERE ledger_id = :journal")
                .param("journal", journal.account().ledgerId()).query(Long.class).single();
    }

    private <T> Race<T> race(int isolation, Runnable initial, Callable<T> left, Callable<T> right) throws Exception {
        return race(isolation, initial, left, right, ignored -> false);
    }

    private <T> Race<T> race(int isolation, Runnable initial, Callable<T> left, Callable<T> right,
                             Predicate<T> markRollback) throws Exception {
        var pids = ConcurrentHashMap.<Integer>newKeySet();
        var snapshots = new CountDownLatch(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> attempt(isolation, initial, left, markRollback, pids, snapshots));
            var b = workers.submit(() -> attempt(isolation, initial, right, markRollback, pids, snapshots));
            return new Race<>(a.get(25, TimeUnit.SECONDS), b.get(25, TimeUnit.SECONDS));
        }
    }

    private <T> Attempt<T> attempt(int isolation, Runnable initial, Callable<T> command, Predicate<T> markRollback,
                                   Set<Integer> pids, CountDownLatch snapshots) {
        try {
            T value = transaction(isolation).execute(status -> {
                var name = isolation == ISOLATION_REPEATABLE_READ ? "repeatable read" : "read committed";
                assertThat(jdbc.sql("SHOW transaction_isolation").query(String.class).single()).isEqualTo(name);
                var pid = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
                assertThat(pids.add(pid)).as("separate PostgreSQL connections").isTrue();
                assertThat(jdbc.sql("SELECT pg_current_snapshot()::text").query(String.class).single()).isNotBlank();
                initial.run();
                snapshots.countDown();
                await(snapshots, "both PostgreSQL transactions reached the initial snapshot before entering the write path");
                var result = unchecked(command);
                // MockMvc resolves RevisionConflict to 409 inside the test's outer transaction.
                if (markRollback.test(result)) status.setRollbackOnly();
                return result;
            });
            return new Attempt<>(value, false);
        } catch (ConcurrencyFailureException error) {
            if (isolation != ISOLATION_REPEATABLE_READ) throw error;
            assertThat(sqlCause(error).getSQLState()).isEqualTo("40001");
            return new Attempt<>(null, true);
        }
    }

    private TransactionTemplate transaction(int isolation) {
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(isolation);
        tx.setTimeout(20);
        return tx;
    }

    private static PSQLException sqlCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException sql) return sql;
        }
        throw new AssertionError("Expected a PostgreSQL error", failure);
    }

    private static <T> T unchecked(Callable<T> action) {
        try {
            return action.call();
        } catch (RuntimeException error) {
            throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private static Map<String, String> decimalText(Map<String, BigDecimal> amounts) {
        return amounts.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().stripTrailingZeros().toPlainString()));
    }

    private int revise(Account account, UUID root, Revision command) throws Exception {
        var payload = """
                {"commandId":"%s","expectedVersion":"%s","action":"REPLACE","reason":"correct execution",
                 "trade":{"quantity":"%s","unitPrice":"10","priceCurrency":"RUB","tradeDate":"%s",
                          "cash":{"amount":"%s","currency":"RUB","date":"%s"},
                          "fee":{"cash":{"amount":"%s","currency":"RUB","date":"%s"},"treatment":"SEPARATE"}}}
                """.formatted(command.id(), root, command.quantity(), DAY.plusDays(1), command.cash(), CASH_DAY, command.fee(), FEE_DAY);
        return mvc.perform(post(base(account) + "/operations/" + root + "/revisions").header("Authorization", bearer)
                .contentType("application/json").content(payload)).andReturn().getResponse().getStatus();
    }

    private void assertManualSlice(Account account, LocalDate day, String quantity, String basis, Map<String, String> cash) throws Exception {
        var response = mvc.perform(get(base(account) + "/positions/" + instrument).header("Authorization", bearer)
                .param("asOf", day.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(quantity));
        if (basis == null) response.andExpect(jsonPath("$.basis.totalCost").doesNotExist());
        else response.andExpect(jsonPath("$.basis.totalCost.numerator").value(basis))
                .andExpect(jsonPath("$.basis.totalCost.denominator").value("1"));
        assertThat(decimalText(ledger.cashTotals(owner, account.accountId(), day))).isEqualTo(cash);
    }

    private Purchase manualPurchase() {
        return new Purchase(instrument, bd("3"), bd("10"), "RUB", DAY, cash("RUB", "-30", DAY), Optional.empty());
    }

    private BrokerLedgerService.Buy buyWithFee(String booked, Fee fee) {
        return new BrokerLedgerService.Buy(new Purchase(instrument, bd("3"), bd("10"), "RUB", DAY,
                cash("RUB", booked, CASH_DAY), Optional.of(fee)));
    }

    private Confirmation deposit(Journal journal, String label) {
        var ref = new ExternalRef("CASH_MOVEMENT", label);
        var evidence = observe(journal, ref, "BOOKED", Optional.of(new OriginalPayment("USD", "7")));
        return new Confirmation(evidence, new BrokerLedgerService.CashFact(BrokerLedgerService.CashKind.DEPOSIT,
                cash("USD", "7", DAY.plusDays(1))),
                List.of(new Origin(Component.CASH, evidence.observationId(), OriginMode.OBSERVED, "payment", null, null)));
    }

    private Journal brokerJournal() {
        var scope = new Scope("fixture", Environment.SANDBOX, UUID.randomUUID().toString());
        var account = new Account(UUID.randomUUID(), UUID.randomUUID());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER')")
                    .param("id", account.accountId()).param("owner", owner).update();
            jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                    .param("id", account.ledgerId()).param("account", account.accountId()).update();
            jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:ledger, :broker, 'SANDBOX')")
                    .param("ledger", account.ledgerId()).param("broker", scope.broker()).update();
            jdbc.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:ledger, :ref)")
                    .param("ledger", account.ledgerId()).param("ref", scope.externalAccountRef()).update();
        });
        return new Journal(account, scope);
    }

    private Confirmation purchase(Journal journal, String label) {
        var ref = new ExternalRef("EXECUTION", label);
        var evidence = observe(journal, ref, "EXECUTED", Optional.of(new OriginalPayment("RUB", "-30")), CASH_DAY.toString());
        var id = evidence.observationId();
        return new Confirmation(evidence, new BrokerLedgerService.Buy(
                new Purchase(instrument, bd("3"), bd("10"), "RUB", DAY, cash("RUB", "-30", CASH_DAY), Optional.empty())),
                List.of(new Origin(Component.CASH, id, OriginMode.OBSERVED, "payment", null, null),
                        new Origin(Component.INSTRUMENT, id, OriginMode.DERIVED, "quantity", "fixture:v1", "3")));
    }

    private Evidence observe(Journal journal, ExternalRef ref, String sourceStatus, Optional<OriginalPayment> payment) {
        return observe(journal, ref, sourceStatus, payment, null);
    }

    private Evidence observe(Journal journal, ExternalRef ref, String sourceStatus, Optional<OriginalPayment> payment, String time) {
        var id = observations.append(owner, journal.account().accountId(), journal.scope(),
                new Input("fixture", "statement", sourceStatus, time, "fixture-binary", new byte[]{1}, payment, Set.of(ref)));
        return new Evidence(UUID.randomUUID(), id, "Proved synthetic component", List.of(ref));
    }

    private Evidence cancellation(Journal journal, Confirmation fill) {
        return observe(journal, fill.evidence().links().getFirst(), "CANCELLED", Optional.empty());
    }

    private UUID confirm(Journal journal, Confirmation command) {
        return broker.confirm(owner, journal.account().accountId(), command.evidence(), command.fact(), command.origins());
    }

    private UUID cancel(Journal journal, Confirmation fill, UUID operation, Evidence cancellation) {
        return broker.cancelConfirmedEffect(owner, journal.account().accountId(), cancellation, operation,
                Component.INSTRUMENT, fill.evidence().observationId());
    }

    private static String base(Account account) {
        return "/api/ledger-accounts/" + account.accountId();
    }

    private static Cash cash(String currency, String value, LocalDate day) {
        return new Cash(currency, bd(value), day);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private <T> T commitBetweenReads(String sql, int occurrence, Callable<T> read, Runnable write) throws Exception {
        var readerThread = new AtomicReference<Thread>();
        var matches = new AtomicInteger();
        var reachedQuery = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        // Pause only between the two real JDBC reads; neither query nor transaction is replaced.
        doAnswer(call -> {
            if (Thread.currentThread() == readerThread.get() && matches.incrementAndGet() == occurrence) {
                reachedQuery.countDown();
                await(committed, "writer committed between two reader queries");
            }
            return call.callRealMethod();
        }).when(jdbc).sql(contains(sql));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var reader = executor.submit(() -> {
                readerThread.set(Thread.currentThread());
                return read.call();
            });
            try {
                await(reachedQuery, "reader reached the selected SQL statement");
                write.run();
            } finally {
                committed.countDown();
            }
            return reader.get(15, TimeUnit.SECONDS);
        }
    }

    private static void await(CountDownLatch latch, String label) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as(label).isTrue();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(label, error);
        }
    }
}
