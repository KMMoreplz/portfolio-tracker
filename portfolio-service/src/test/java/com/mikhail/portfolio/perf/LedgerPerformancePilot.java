package com.mikhail.portfolio.perf;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.*;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerService.*;
import com.mikhail.portfolio.ledger.LedgerReplayService;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.mikhail.portfolio.perf.PilotFixture.*;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in pilot: unlike *Test, this class is not included in the normal Surefire pattern. */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url="})
class LedgerPerformancePilot {
    private static final int RUNS = 3;
    private static final List<Integer> BATCH_SIZES = List.of(32, 128);
    private static final int BROKER_HISTORY_SIZE = 10_000;
    private static final com.sun.management.OperatingSystemMXBean OS = ManagementFactory
            .getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements", "-c", "pg_stat_statements.track=top",
                    "-c", "timezone=UTC")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // pgjdbc can send the JVM default zone at connection startup; set the actual session calendar too.
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET TIME ZONE 'UTC'");
    }

    @Autowired JdbcClient jdbc;
    @Autowired JdbcTemplate sql;
    @Autowired ManualLedgerService manual;
    @Autowired LedgerReplayService revisions;
    @Autowired BrokerLedgerService broker;
    @Autowired BrokerLedgerObservationStore observations;
    @Autowired PlatformTransactionManager tx;
    @Autowired ObjectMapper json;
    private final List<Sample> samples = new ArrayList<>();

    record Sample(String scenario, int repeat, double wallMs, double jvmCpuMs,
                  long heapBeforeBytes, long sampledHeapPeakBytes, long statements, long returnedOrAffectedRows,
                  long dbTempFiles, long dbTempBytes, double dbExecutionMs, List<Map<String, Object>> topStatements) {}
    record BatchFact(Evidence decision, CashFact fact, Origin origin) {}
    record BoundBroker(long owner, UUID account, UUID journal, Scope scope) {}
    record Plan(String name, String sql, Object[] parameters) {}
    record PositionRead(Instrument instrument, ManualLedgerService.PositionSnapshot snapshot,
                        ManualLedgerService.BondPosition bond) {}
    record AccountSnapshot(List<PositionRead> positions, Map<String, BigDecimal> cash, String isolation) {}

    @Test
    void exerciseRealLedgerAtProtocolScale() throws Exception {
        var output = System.getProperty("e27.output");
        assertThat(output).as("Use -De27.output=<new output directory>").isNotBlank();
        var out = Path.of(output);
        Files.createDirectory(out);
        boolean threeFirst = Boolean.getBoolean("e27.threeFirst");
        var binding = POSTGRES.getContainerInfo().getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432));
        assertThat(binding).hasSize(1);
        assertThat(binding[0].getHostIp()).isEqualTo("127.0.0.1");
        sql.execute("CREATE EXTENSION pg_stat_statements");
        var postgresBefore = postgresResources();
        var jvmBefore = processResources();
        var env = sql.queryForMap("""
                SELECT current_setting('server_version') AS version, current_setting('shared_buffers') AS shared_buffers,
                       current_setting('work_mem') AS work_mem, current_setting('max_parallel_workers') AS parallel_workers,
                       current_setting('pg_stat_statements.track') AS stats_track, current_setting('TimeZone') AS timezone
                """);
        assertThat(env.get("timezone")).isEqualTo("UTC");
        var txn = new TransactionTemplate(tx);
        var snapshotTx = new TransactionTemplate(tx);
        snapshotTx.setReadOnly(true);
        snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        long start = System.nanoTime();
        var profiles = PilotFixture.load(jdbc, sql, txn, manual);
        var seedMs = (System.nanoTime() - start) / 1e6;
        sql.execute("ANALYZE");
        assertThat(sql.queryForObject("SELECT count(*) FROM ledger_operation", Long.class)).isEqualTo(30_000L);
        var references = profiles.stream().map(p -> oracle(p, Map.of(), TO)).toList();
        for (var profile : profiles) {
            assertThat(profile.events()).hasSize(10_000);
            assertThat(profile.instruments()).hasSize(100);
            assertThat(profile.instruments().stream().filter(Instrument::bond)).hasSize(10);
            assertThat(effectiveCount(profile)).isEqualTo(10_000L);
        }
        assertThat(profiles.stream().flatMap(p -> p.instruments().stream()).distinct()).hasSize(GLOBAL_INSTRUMENTS);
        assertThat(references.getFirst().cash().keySet()).containsExactlyInAnyOrder("RUB", "USD");
        assertThat(references.getFirst().positions().values()).contains(0).anyMatch(q -> q > 0);

        Supplier<AccountSnapshot> one = () -> readAccount(snapshotTx, profiles.getFirst(), () -> {});
        Supplier<List<AccountSnapshot>> three = () -> inParallel(profiles.stream().<Callable<AccountSnapshot>>map(p ->
                () -> readAccount(snapshotTx, p, () -> {})).toList());
        for (int repeat = 1; repeat <= RUNS; repeat++) {
            if (threeFirst) verifyAll(measure("snapshot-three", repeat, three), references);
            verifyAccount(measure("snapshot-one", repeat, one), references.getFirst());
            if (!threeFirst) verifyAll(measure("snapshot-three", repeat, three), references);
        }

        var first = profiles.getFirst();
        var owned = plans(first);
        for (int repeat = 1; repeat <= RUNS; repeat++) {
            measure("select-account-time", repeat, () -> {
                var timeline = owned.getFirst();
                var expected = first.events().stream().filter(e -> !e.day().isBefore(TO.minusDays(89))).count();
                assertThat(sql.queryForObject(timeline.sql(), Long.class, timeline.parameters())).isEqualTo(expected);
            });
        }
        var timeline = owned.getFirst();
        var foreign = timeline.parameters().clone();
        foreign[0] = profiles.get(1).owner();
        assertThat(sql.queryForObject(timeline.sql(), Long.class, foreign)).isZero();
        var planResults = new ArrayList<Map<String, Object>>();
        for (var plan : owned) {
            var explain = sql.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + plan.sql(), String.class, plan.parameters());
            planResults.add(Map.of("query", plan.name(), "sql", plan.sql(), "plan", json.readTree(explain)));
        }
        write(out, "explain.json", planResults);

        var corrections = new ArrayList<Map<String, Object>>();
        for (var p : profiles) {
            var early = p.early();
            var recent = p.recent();
            var earlyReplacement = early.multiply(2);
            var recentReplacement = recent.withQuantity(-1);
            int repeat = p.index() + 1;
            verifyCutoff(p, early, Map.of(), early.day().plusDays(1));
            measure("revise-early", repeat, () -> revise(p, early, earlyReplacement));
            var afterEarly = Map.of(early.id(), earlyReplacement);
            var earlyExpected = oracle(p, afterEarly, TO);
            measure("refresh-after-early", repeat, () -> verifyRefresh(p, early, earlyExpected));
            verifyCutoff(p, early, afterEarly, early.day().minusDays(1));
            verifyCutoff(p, early, afterEarly, early.day().plusDays(1));
            verifyAccount(readAccount(snapshotTx, p, () -> {}), earlyExpected);
            measure("revise-recent", repeat, () -> revise(p, recent, recentReplacement));
            var afterRecent = Map.of(early.id(), earlyReplacement, recent.id(), recentReplacement);
            var expected = oracle(p, afterRecent, TO);
            measure("refresh-after-recent", repeat, () -> verifyRefresh(p, recent, expected));
            verifyCutoff(p, recent, afterRecent, recent.day().minusDays(1));
            verifyCutoff(p, recent, afterRecent, recent.day().plusDays(1));
            verifyAccount(readAccount(snapshotTx, p, () -> {}), expected);
            assertThat(effectiveCount(p)).isEqualTo(10_000L);
            assertThat(rawCount(p.account().ledgerId())).isEqualTo(10_002L);
            corrections.add(Map.of("profile", p.index(), "earlyTradeDate", early.day().toString(),
                    "recentTradeDate", recent.day().toString(), "beforeCash", references.get(p.index()).cash(),
                    "afterCash", expected.cash(), "earlyPositionBefore", references.get(p.index()).positions().get(early.instrument().id()),
                    "earlyPositionAfter", expected.positions().get(early.instrument().id()),
                    "recentPositionBefore", references.get(p.index()).positions().get(recent.instrument().id()),
                    "recentPositionAfter", expected.positions().get(recent.instrument().id()),
                    "affectedInstrumentDates", Map.of("early", datesAfter(p, early), "recent", datesAfter(p, recent))));
        }
        var changed = Map.of(first.early().id(), first.early().multiply(2), first.recent().id(), first.recent().withQuantity(-1));
        var snapshotProof = verifySnapshotDuringCommit(snapshotTx, first, changed);

        var batchChecks = new ArrayList<Map<String, Object>>();
        var b = boundBroker(first.owner(), txn, "loaded");
        long seedBrokerStart = System.nanoTime();
        seedBrokerHistory(b, txn);
        double brokerSeedMs = (System.nanoTime() - seedBrokerStart) / 1e6;
        sql.execute("ANALYZE");
        int cashBefore = BROKER_HISTORY_SIZE;
        long countBefore = BROKER_HISTORY_SIZE;
        for (int repeat = 1; repeat <= RUNS; repeat++) {
            for (int size : BATCH_SIZES) {
                var check = checkBatch(b, txn, repeat, size, cashBefore, countBefore);
                batchChecks.add(check);
                cashBefore = (Integer) check.get("afterLateCancellationRub");
                countBefore = (Long) check.get("originalFacts");
            }
        }
        var postgresAfter = postgresResources();
        var jvmAfter = processResources();
        var databaseBytes = sql.queryForObject("SELECT pg_database_size(current_database())", Long.class);
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("fixture", Map.of("generator", "deterministic-e27-v1", "profiles", 3, "operationsPerProfile", 10_000,
                "instrumentsPerProfile", 100, "uniqueInstruments", GLOBAL_INSTRUMENTS, "bondsPerProfile", 10,
                "from", FROM.toString(), "through", TO.toString(), "reportCalendar", "UTC", "priceFxIndexPoints", 0));
        report.put("environment", Map.of("java", System.getProperty("java.version"), "vm", System.getProperty("java.vm.name"),
                "os", System.getProperty("os.name") + " " + System.getProperty("os.arch"),
                "javaProcessors", Runtime.getRuntime().availableProcessors(), "hostVisibleMemoryBytes", OS.getTotalMemorySize(),
                "maxJavaHeapBytes", Runtime.getRuntime().maxMemory(), "postgres", env,
                "pgImageId", POSTGRES.getContainerInfo().getImageId(), "dbBindHost", binding[0].getHostIp()));
        report.put("seedSqlMs", seedMs);
        report.put("correctionChecks", corrections);
        report.put("snapshotBoundary", "owner + account + asOf; all positions and currencies read under one read-only REPEATABLE READ transaction; return after commit, compare outside timer; no persisted projection");
        report.put("snapshotConcurrency", snapshotProof);
        report.put("firstReplay", threeFirst ? "snapshot-three" : "snapshot-one");
        report.put("sampleNotes", "First replay is post-seed (warm OS/DB pages; first use of JVM replay path), not a cold disk benchmark. CPU is process-wide. Heap maximum is sampled; working set and PostgreSQL cgroup peak are lifetime. SQL counts are top-level PostgreSQL statements, including transaction control, excluding the stats probes.");
        report.put("measurements", samples);
        report.put("postgresCgroupBefore", postgresBefore);
        report.put("postgresCgroupAfter", postgresAfter);
        report.put("databaseBytesAfter", databaseBytes);
        report.put("externalClientsConfigured", 0);
        report.put("jvmWorkingSetBefore", jvmBefore);
        report.put("jvmWorkingSetAfter", jvmAfter);
        report.put("batch", Map.of("sizes", BATCH_SIZES, "historyBeforeBatches", BROKER_HISTORY_SIZE,
                "historySeedMs", brokerSeedMs, "fixture", "evidenced historical RUB deposits; batches use the same journal",
                "scope", "local transaction over canonical confirmation service; no external importer or durable ACK", "checks", batchChecks));
        write(out, "pilot.json", report);
    }

    private long rawCount(UUID journal) {
        return sql.queryForObject("SELECT count(*) FROM ledger_operation WHERE ledger_id = ?", Long.class, journal);
    }

    private long effectiveCount(Profile profile) {
        return sql.queryForObject("SELECT count(*) FROM ledger_replay_operation WHERE ledger_id = ?", Long.class, profile.account().ledgerId());
    }

    private AccountSnapshot readAccount(TransactionTemplate snapshotTx, Profile p, Runnable afterPositions) {
        return snapshotTx.execute(status -> {
            var isolation = sql.queryForObject("SHOW transaction_isolation", String.class);
            assertThat(isolation).isEqualTo("repeatable read");
            assertThat(sql.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
            var positions = p.instruments().stream().map(instrument -> readPosition(p, instrument, TO)).toList();
            afterPositions.run();
            return new AccountSnapshot(positions, manual.cashTotals(p.owner(), p.account().accountId(), TO), isolation);
        });
    }

    private void verifyAll(List<AccountSnapshot> snapshots, List<Totals> references) {
        assertThat(snapshots).hasSameSizeAs(references);
        for (int i = 0; i < references.size(); i++) verifyAccount(snapshots.get(i), references.get(i));
    }

    private void verifyAccount(AccountSnapshot snapshot, Totals expected) {
        assertThat(snapshot.isolation()).isEqualTo("repeatable read");
        assertThat(snapshot.positions().stream().map(p -> p.instrument().id()).toList())
                .containsExactlyInAnyOrderElementsOf(expected.positions().keySet());
        for (var position : snapshot.positions()) verifyPosition(position, expected);
        assertCash(snapshot.cash(), expected);
    }

    private Map<String, Object> verifySnapshotDuringCommit(TransactionTemplate snapshotTx, Profile p, Map<UUID, Event> changes) throws Exception {
        var before = oracle(p, changes, TO);
        // An independent revision changes BOTH quantity and cash between the two read phases.
        var original = p.events().reversed().stream().filter(event -> !event.instrument().bond()).findFirst().orElseThrow();
        assertThat(original.quantity()).isLessThan(-1);
        var replacement = original.withQuantity(original.quantity() + 1);
        try (var writer = Executors.newSingleThreadExecutor()) {
            var old = readAccount(snapshotTx, p, () -> {
                try {
                    writer.submit(() -> revise(p, original, replacement)).get(20, SECONDS);
                } catch (Exception ex) {
                    throw new IllegalStateException("Writer did not commit during account snapshot", ex);
                }
            });
            verifyAccount(old, before);
        }
        var afterChanges = new java.util.HashMap<>(changes);
        afterChanges.put(original.id(), replacement);
        var after = oracle(p, afterChanges, TO);
        verifyAccount(readAccount(snapshotTx, p, () -> {}), after);
        long instrument = original.instrument().id();
        assertThat(after.positions().get(instrument)).isNotEqualTo(before.positions().get(instrument));
        assertThat(after.cash()).isNotEqualTo(before.cash());
        return Map.of("instrumentId", instrument, "oldQuantity", before.positions().get(instrument),
                "freshQuantity", after.positions().get(instrument), "oldCash", before.cash(), "freshCash", after.cash());
    }

    private static long datesAfter(Profile profile, Event edited) {
        return profile.events().stream().filter(e -> e.instrument().equals(edited.instrument()) && !e.day().isBefore(edited.day()))
                .map(Event::day).distinct().count();
    }

    private void verifyRefresh(Profile profile, Event edited, Totals expected) {
        verifyPosition(readPosition(profile, edited.instrument(), TO), expected);
        verifyCash(profile, expected, TO);
    }

    private void verifyCutoff(Profile profile, Event event, Map<UUID, Event> changes, LocalDate day) {
        var estimate = oracle(profile, changes, day);
        verifyPosition(readPosition(profile, event.instrument(), day), estimate);
        verifyCash(profile, estimate, day);
    }

    private PositionRead readPosition(Profile profile, Instrument instrument, LocalDate asOf) {
        var snapshot = manual.positionSnapshot(profile.owner(), profile.account().accountId(), instrument.id(), asOf);
        var bond = instrument.bond() ? manual.bondPosition(profile.owner(), profile.account().accountId(), instrument.id(), asOf) : null;
        return new PositionRead(instrument, snapshot, bond);
    }

    private void verifyPosition(PositionRead read, Totals expected) {
        var instrument = read.instrument();
        var snapshot = read.snapshot();
        assertThat(snapshot.quantityStatus()).isEqualTo(ManualLedgerService.QuantityStatus.ESTABLISHED);
        var position = snapshot.position();
        var quantity = expected.positions().get(instrument.id());
        assertThat(position.quantity()).isEqualByComparingTo(BigDecimal.valueOf(quantity));
        if (instrument.bond()) {
            assertThat(position.basis()).isEmpty();
            if (snapshot.asOf().equals(TO)) {
                var bond = read.bond();
                assertThat(bond.settledQuantity()).isEqualByComparingTo(BigDecimal.valueOf(quantity));
                if (quantity > 0) {
                    var nominal = bond.nominal().orElseThrow();
                    assertThat(nominal.amount()).isEqualByComparingTo("100");
                    assertThat(nominal.currency()).isEqualTo(instrument.currency());
                }
            }
        } else if (quantity == 0) {
            assertThat(position.basis()).isEmpty();
        } else {
            var basis = position.basis().orElseThrow();
            var total = basis.totalCost().orElseThrow();
            assertThat(basis.currency()).isEqualTo(instrument.currency());
            assertThat(total.denominator()).hasToString("1");
            assertThat(total.numerator()).hasToString(expected.costs().get(instrument.id()).toString());
        }
    }

    private void verifyCash(Profile p, Totals expected, LocalDate asOf) {
        assertCash(manual.cashTotals(p.owner(), p.account().accountId(), asOf), expected);
    }

    private void assertCash(Map<String, BigDecimal> cash, Totals expected) {
        var actual = cash.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, item -> item.getValue().intValueExact()));
        assertThat(actual).isEqualTo(expected.cash());
    }

    private void revise(Profile p, Event original, Event replacement) {
        var command = UUID.randomUUID();
        String currency = original.instrument().currency();
        var cashDay = replacement.day().plusDays(1);
        var fee = replacement.fee() == 0 ? null : new Fee(new Cash(currency, BigDecimal.valueOf(replacement.fee()), cashDay),
                ManualLedgerService.FeeTreatment.SEPARATE);
        var input = new LedgerReplayService.Replacement(BigDecimal.valueOf(Math.abs(replacement.quantity())),
                BigDecimal.valueOf(replacement.unitPrice()), currency, replacement.day(),
                new Cash(currency, BigDecimal.valueOf(replacement.cash()), cashDay), fee);
        assertThat(revisions.revise(p.owner(), p.account().accountId(), original.id(), command, original.id(), "E2.7 fixture", input))
                .isEqualTo(command);
    }

    private BoundBroker boundBroker(long owner, TransactionTemplate txn, String name) {
        return txn.execute(status -> {
            var account = UUID.randomUUID();
            var journal = UUID.randomUUID();
            var scope = new Scope("e27-fixture", Environment.SANDBOX, "benchmark-" + name);
            sql.update("INSERT INTO ledger_account (id, owner_id, mode) VALUES (?, ?, 'BROKER')", account, owner);
            sql.update("INSERT INTO account_ledger (id, account_id) VALUES (?, ?)", journal, account);
            sql.update("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (?, ?, 'SANDBOX')", journal, scope.broker());
            sql.update("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (?, ?)", journal, scope.externalAccountRef());
            return new BoundBroker(owner, account, journal, scope);
        });
    }

    private BatchFact deposit(BoundBroker b, String refValue, int amount, LocalDate day) {
        var ref = new ExternalRef("CASH_MOVEMENT", refValue);
        var observation = observations.append(b.owner(), b.account(), b.scope(), new Input("fixture", "e27 local",
                "POSTED", day.toString(), "text/plain", refValue.getBytes(StandardCharsets.UTF_8),
                Optional.of(new OriginalPayment("RUB", Integer.toString(amount))), Set.of(ref)));
        var decision = new Evidence(UUID.randomUUID(), observation, "E2.7 independent posting", List.of(ref));
        return new BatchFact(decision, new CashFact(CashKind.DEPOSIT, new Cash("RUB", BigDecimal.valueOf(amount), day)),
                new Origin(Component.CASH, observation, OriginMode.OBSERVED, "payment", null, null));
    }

    private void seedBrokerHistory(BoundBroker b, TransactionTemplate txn) {
        txn.executeWithoutResult(status -> {
            sql.execute("""
                    CREATE TEMP TABLE e27_broker_history (op uuid, observation uuid, decision uuid,
                        nonce text, cash_day date) ON COMMIT DROP
                    """);
            int seeded = sql.update("""
                    INSERT INTO e27_broker_history
                    SELECT md5(? || ':op:' || n)::uuid, md5(? || ':observation:' || n)::uuid,
                        md5(? || ':decision:' || n)::uuid, ? || ':history:' || n, ?::date - (n % 1000)
                    FROM generate_series(1, ?) AS n
                    """, b.journal().toString(), b.journal().toString(), b.journal().toString(),
                    b.journal().toString(), TO.minusDays(90), BROKER_HISTORY_SIZE);
            assertThat(seeded).isEqualTo(BROKER_HISTORY_SIZE);
            sql.update("""
                    INSERT INTO ledger_broker_observation (id, ledger_id, external_account_ref, source_method,
                        request_context, source_status, source_time_text, payload_format, payload, original_payment_currency,
                        original_payment_text)
                    SELECT observation, ?, ?, 'fixture', 'loaded e27 history', 'POSTED', cash_day::text,
                        'text/plain', convert_to(nonce, 'UTF8'), 'RUB', '1' FROM e27_broker_history
                    """, b.journal(), b.scope().externalAccountRef());
            sql.update("""
                    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by, recorded_at)
                    SELECT op, ?, 'DEPOSIT', 'BROKER', 'CONFIRMED', ?, cash_day::timestamp AT TIME ZONE 'UTC' FROM e27_broker_history
                    """, b.journal(), b.owner());
            sql.update("""
                    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                    SELECT op, 'RUB', 1, cash_day FROM e27_broker_history
                    """);
            sql.update("""
                    INSERT INTO ledger_broker_decision (id, ledger_id, observation_id, operation_id, status, basis,
                        request_sha256, application_sha256)
                    SELECT decision, ?, observation, op, 'CONFIRMED', 'already accepted synthetic history',
                        encode(sha256(convert_to(nonce, 'UTF8')), 'hex'),
                        encode(sha256(convert_to(nonce || ':applied', 'UTF8')), 'hex') FROM e27_broker_history
                    """, b.journal());
            sql.update("""
                    INSERT INTO ledger_component_origin (ledger_id, operation_id, component, observation_id, mode, source_field)
                    SELECT ?, op, 'CASH', observation, 'OBSERVED', 'payment' FROM e27_broker_history
                    """, b.journal());
        });
        assertThat(rawCount(b.journal())).isEqualTo(BROKER_HISTORY_SIZE);
        assertBrokerCash(b, TO, BROKER_HISTORY_SIZE);
    }

    private Map<String, Object> checkBatch(BoundBroker b, TransactionTemplate txn, int repeat, int size,
                                            int cashBefore, long countBefore) throws Exception {
        assertThat(rawCount(b.journal())).isEqualTo(countBefore);
        assertBrokerCash(b, TO, cashBefore);
        var inputs = new ArrayList<BatchFact>();
        var prefix = "batch-" + size + "-" + repeat + "-";
        for (int i = 0; i < size; i++) inputs.add(deposit(b, prefix + i, 1 + i, TO.minusDays(1)));
        Supplier<List<UUID>> apply = () -> txn.execute(status -> inputs.stream().map(f -> confirm(b, f)).toList());
        var afterApply = cashBefore + size * (size + 1) / 2;
        var first = measure("batch-apply-" + size, repeat, apply);
        assertThat(first).hasSize(size).doesNotHaveDuplicates();
        assertBrokerCash(b, TO, afterApply);
        var second = measure("batch-repeat-" + size, repeat, apply);
        assertThat(second).containsExactlyElementsOf(first);
        assertThat(rawCount(b.journal())).isEqualTo(countBefore + size);
        assertBrokerCash(b, TO, afterApply);

        var past = TO.minusDays(40);
        var pastBefore = broker.confirmedCash(b.owner(), b.account(), past).get("RUB").intValueExact();
        var late = deposit(b, prefix + "late-independent", 7, past);
        measure("batch-late-fact-" + size, repeat, () -> confirm(b, late));
        assertBrokerCash(b, past, pastBefore + 7);
        assertBrokerCash(b, TO, afterApply + 7);

        var original = inputs.getFirst();
        var ref = original.decision().links().getFirst();
        var cancellation = observations.append(b.owner(), b.account(), b.scope(), new Input("fixture", "e27 local",
                "CANCELED", TO.toString(), "text/plain", ref.value().getBytes(StandardCharsets.UTF_8),
                Optional.empty(), Set.of(ref)));
        var proof = new Evidence(UUID.randomUUID(), cancellation, "Late cancellation of original deposit", List.of(ref));
        Supplier<UUID> cancel = () -> broker.cancelConfirmedEffect(b.owner(), b.account(), proof, first.getFirst(),
                Component.CASH, original.origin().observationId());
        assertThat(measure("batch-late-revision-" + size, repeat, cancel)).isEqualTo(proof.decisionId());
        assertThat(cancel.get()).isEqualTo(proof.decisionId());
        var finalAmount = afterApply + 7 - original.fact().cash().amount().intValueExact();
        assertBrokerCash(b, past, pastBefore + 7);
        assertBrokerCash(b, TO, finalAmount);
        var countAfter = countBefore + size + 1;
        assertThat(rawCount(b.journal())).isEqualTo(countAfter);
        assertThat(sql.queryForObject("SELECT count(*) FROM ledger_broker_cancellation WHERE operation_id = ?",
                Long.class, first.getFirst())).isEqualTo(1L);
        assertThat(sql.queryForObject("SELECT amount FROM ledger_cash_movement WHERE operation_id = ?",
                BigDecimal.class, first.getFirst())).isEqualByComparingTo("1");
        return Map.of("repeat", repeat, "size", size, "factsBefore", countBefore, "cashBeforeRub", cashBefore,
                "afterApplyAndRepeatRub", afterApply, "pastBeforeRub", pastBefore, "lateFactRub", 7,
                "afterLateCancellationRub", finalAmount, "originalFacts", countAfter, "cancellations", 1);
    }

    private void assertBrokerCash(BoundBroker b, LocalDate cut, int amount) {
        var actual = broker.confirmedCash(b.owner(), b.account(), cut);
        assertThat(actual).containsOnlyKeys("RUB");
        assertThat(actual.get("RUB")).isEqualByComparingTo(Integer.toString(amount));
    }

    private UUID confirm(BoundBroker b, BatchFact f) {
        return broker.confirm(b.owner(), b.account(), f.decision(), f.fact(), List.of(f.origin()));
    }

    private static <T> List<T> inParallel(List<Callable<T>> tasks) {
        try (var pool = Executors.newFixedThreadPool(tasks.size())) {
            var ready = new CountDownLatch(tasks.size());
            var start = new CountDownLatch(1);
            var results = tasks.stream().map(task -> pool.submit(() -> {
                ready.countDown();
                if (!start.await(20, SECONDS)) throw new IllegalStateException("Concurrent start timed out");
                return task.call();
            })).toList();
            if (!ready.await(20, SECONDS)) throw new IllegalStateException("Concurrent workers did not get ready");
            start.countDown();
            var items = new ArrayList<T>();
            for (var result : results) items.add(result.get(120, SECONDS));
            return List.copyOf(items);
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent replay failed", ex);
        }
    }

    private List<Plan> plans(Profile profile) {
        return List.of(new Plan("owner-account-time", """
                SELECT count(*) FROM ledger_account a JOIN account_ledger l ON l.account_id = a.id
                  JOIN ledger_replay_operation o ON o.ledger_id = l.id
                WHERE a.owner_id = ? AND a.id = ? AND o.recorded_at >= ?::date AND o.recorded_at < ?::date
                """, new Object[]{profile.owner(), profile.account().accountId(), TO.minusDays(89), TO.plusDays(1)}),
                new Plan("position-instrument-time-slice", """
                        SELECT m.trade_date, m.quantity FROM ledger_replay_operation o
                          JOIN ledger_instrument_movement m ON m.operation_id = o.id
                        WHERE o.ledger_id = ? AND m.instrument_id = ? AND m.trade_date <= ? ORDER BY m.trade_date
                        """, new Object[]{profile.account().ledgerId(), profile.early().instrument().id(), TO}),
                new Plan("manual-cash-totals", """
                        SELECT m.currency, sum(m.amount) AS total
                        FROM ledger_replay_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                        WHERE o.ledger_id = ? AND m.cash_effect AND NOT m.disputed AND NOT m.undated AND m.cash_date <= ?
                        GROUP BY m.currency
                        """, new Object[]{profile.account().ledgerId(), TO}));
    }

    private void measure(String name, int run, Runnable action) throws Exception {
        measure(name, run, () -> { action.run(); return null; });
    }

    private <T> T measure(String name, int run, Supplier<T> action) throws Exception {
        sql.queryForList("SELECT pg_stat_statements_reset()");
        var tempBefore = temp();
        var heapBefore = heap();
        var peak = new AtomicLong(heapBefore);
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> peak.accumulateAndGet(heap(), Math::max), 0, 20, MILLISECONDS);
        long cpu = OS.getProcessCpuTime();
        long start = System.nanoTime();
        T result;
        double elapsed;
        double cpuMs;
        try {
            result = action.get();
            elapsed = (System.nanoTime() - start) / 1e6;
            cpuMs = (OS.getProcessCpuTime() - cpu) / 1e6;
        } finally {
            peak.accumulateAndGet(heap(), Math::max);
            sampler.shutdownNow();
            if (!sampler.awaitTermination(2, SECONDS)) throw new IllegalStateException("Heap sampler did not stop");
        }
        var tempAfter = temp();
        var totals = sql.queryForMap("""
                SELECT coalesce(sum(calls), 0) AS calls, coalesce(sum(rows), 0) AS rows,
                    coalesce(sum(total_exec_time), 0) AS exec_ms
                FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname=current_database())
                  AND query NOT LIKE '%pg_stat_%'
                """);
        var top = sql.queryForList("""
                SELECT query, calls, rows, total_exec_time FROM pg_stat_statements WHERE query NOT LIKE '%pg_stat_%'
                ORDER BY total_exec_time DESC LIMIT 6
                """);
        var sample = new Sample(name, run, elapsed, cpuMs, heapBefore, peak.get(),
                ((Number) totals.get("calls")).longValue(), ((Number) totals.get("rows")).longValue(),
                tempAfter[0] - tempBefore[0], tempAfter[1] - tempBefore[1], ((Number) totals.get("exec_ms")).doubleValue(), top);
        samples.add(sample);
        System.out.printf(java.util.Locale.ROOT, "E27 %-21s run=%d wall_ms=%.2f sql=%d heap_peak=%d%n", name, run,
                sample.wallMs(), sample.statements(), sample.sampledHeapPeakBytes());
        return result;
    }

    private long[] temp() {
        return sql.queryForObject("SELECT temp_files, temp_bytes FROM pg_stat_database WHERE datname=current_database()",
                (rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)});
    }

    private static long heap() { return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(); }

    private static Map<String, Object> processResources() throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            var process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "$p = Get-Process -Id " + ProcessHandle.current().pid() + "; $p.WorkingSet64; $p.PeakWorkingSet64").start();
            if (!process.waitFor(15, SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("Working set probe timed out");
            }
            var values = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).lines().toList();
            assertThat(process.exitValue()).isZero();
            assertThat(values).hasSize(2);
            return Map.of("workingSetBytes", Long.parseLong(values.get(0).strip()), "lifetimePeakBytes", Long.parseLong(values.get(1).strip()));
        }
        var proc = Path.of("/proc/self/status");
        if (!Files.isRegularFile(proc)) return Map.of("available", false);
        return Files.readAllLines(proc).stream().filter(line -> line.startsWith("VmRSS:") || line.startsWith("VmHWM:"))
                .collect(Collectors.toMap(line -> line.startsWith("VmRSS") ? "workingSetBytes" : "lifetimePeakBytes",
                        line -> Long.parseLong(line.split("\\s+")[1]) * 1024));
    }

    private static String postgresResources() throws Exception {
        var result = POSTGRES.execInContainer("sh", "-ec", """
                for key in cpu.stat cpu.max memory.current memory.peak memory.max memory.events memory.swap.current; do
                  if [ -r /sys/fs/cgroup/$key ]; then printf '%s\n' "$key"; cat /sys/fs/cgroup/$key; fi
                done
                df -k /var/lib/postgresql/data
                """);
        assertThat(result.getExitCode()).isZero();
        return result.getStdout();
    }

    private void write(Path dir, String file, Object value) throws Exception {
        Files.writeString(dir.resolve(file), json.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n", CREATE_NEW, WRITE);
    }
}
