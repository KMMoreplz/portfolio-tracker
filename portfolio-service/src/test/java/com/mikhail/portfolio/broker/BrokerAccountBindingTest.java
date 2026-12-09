package com.mikhail.portfolio.broker;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class BrokerAccountBindingTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");
    private static JdbcClient jdbc;
    private static TransactionTemplate tx;
    private static final String X = "fixture-source-x";
    private static final String Y = "fixture-source-y";

    @BeforeAll static void migrate() {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = JdbcClient.create(source);
        tx = new TransactionTemplate(new JdbcTransactionManager(source));
        Flyway.configure().dataSource(source).defaultSchema("public")
                .locations("classpath:db/migration", "classpath:db/roles").load().migrate();
    }

    @Test void ownerScopeIncludesEnvironmentAndDoesNotExposeOrReuseAnotherOwnersLedger() {
        long a = user(), b = user();
        var prod = binding("PRODUCTION");
        var sandbox = binding("SANDBOX");
        assertEquals("BOUND", bind(a, prod, X, null, "FIRST_BINDING"));
        assertEquals("BOUND", bind(b, prod, X, null, "FIRST_BINDING"));
        assertEquals("BOUND", bind(a, sandbox, X, null, "FIRST_BINDING"));
        assertEquals(2, ledgers(a));
        assertEquals(1, ledgers(b));
        assertEquals("NOT_VISIBLE", bind(b, prod, X, account(a, "PRODUCTION"), "CONTINUITY_CONFIRMED"));
        assertEquals("NOT_VISIBLE", bind(b, prod, X, UUID.randomUUID(), "CONTINUITY_CONFIRMED"));
        assertEquals("NOT_VISIBLE", bind(a, sandbox, X, account(a, "PRODUCTION"), "CONTINUITY_CONFIRMED"));
    }

    @Test void uncertainReconnectDoesNotDuplicateOrModifyLedgerAndProvenContinuityPreservesIt() {
        long owner = user();
        var prod = binding("PRODUCTION");
        assertEquals("BOUND", bind(owner, prod, X, null, "FIRST_BINDING"));
        var account = account(owner, "PRODUCTION");
        var ledger = ledger(account);
        var existingObservation = jdbc.sql("""
                INSERT INTO ledger_broker_observation(id, ledger_id, external_account_ref, source_method,
                    request_context,payload_format,payload) VALUES (:id,:ledger,:ref,'fixture','fixture','text/plain',decode('78','hex'))
                RETURNING id
                """).param("id", UUID.randomUUID()).param("ledger", ledger).param("ref", X).query(UUID.class).single();
        assertEquals("REVIEW_REQUIRED", bind(owner, prod, X, account, "UNVERIFIED"));
        assertEquals("REVIEW_REQUIRED", bind(owner, prod, Y, null, "FIRST_BINDING"));
        assertEquals(1, ledgers(owner));
        assertEquals(1, refs(ledger));
        assertEquals("BOUND", bind(owner, prod, Y, account, "CONTINUITY_CONFIRMED"));
        assertEquals("BOUND", bind(owner, prod, Y, account, "CONTINUITY_CONFIRMED"));
        assertEquals(account, account(owner, "PRODUCTION"));
        assertEquals(ledger, ledger(account));
        assertEquals(1, ledgers(owner));
        assertEquals(2, refs(ledger));
        assertEquals(ledger, jdbc.sql("SELECT ledger_id FROM ledger_broker_observation WHERE id=:id")
                .param("id", existingObservation).query(UUID.class).single());
        assertEquals("REVIEW_REQUIRED", bind(owner, prod, Y, null, "DISTINCT_ACCOUNT_CONFIRMED"));
        assertEquals("BOUND", bind(owner, prod, "fixture-independent", null, "DISTINCT_ACCOUNT_CONFIRMED"));
        assertEquals(2, ledgers(owner));
    }

    @Test void firstBindingPreservesTheLocalAccountIdReservedForTheCredential() {
        long owner = user();
        var proposed = UUID.randomUUID();
        var environment = binding("PRODUCTION");
        assertEquals("BOUND", bind(owner, environment, X, proposed, "FIRST_BINDING"));
        assertEquals(proposed, account(owner, "PRODUCTION"));
        assertEquals(1, ledgers(owner));
        assertEquals("BOUND", bind(owner, environment, X, proposed, "FIRST_BINDING"));
        assertEquals("REVIEW_REQUIRED", bind(owner, environment, Y, proposed, "FIRST_BINDING"));
        assertEquals("REVIEW_REQUIRED", bind(owner, environment, Y, proposed, "DISTINCT_ACCOUNT_CONFIRMED"));
        assertEquals(1, ledgers(owner));
    }

    @Test void simultaneousFirstBindingAttemptsCannotCreateTwoLedgers() throws Exception {
        long owner = user();
        var prod = binding("PRODUCTION");
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> contend(owner, prod, ready, go));
            var second = pool.submit(() -> contend(owner, prod, ready, go));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertEquals(java.util.Set.of("BOUND", "REVIEW_REQUIRED"),
                    java.util.Set.of(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS)));
        }
        assertEquals(1, ledgers(owner));
    }

    @Test void depositPermitIsOneTimeAndBoundToVerifiedCallerSessionScopeAndExpiry() throws Exception {
        long owner = user();
        var binding = UUID.randomUUID();
        var connection = UUID.randomUUID();
        var account = UUID.randomUUID();
        var session = UUID.randomUUID();
        var now = Instant.parse("2026-01-01T00:00:00Z");
        var active = new AtomicBoolean(true);
        BiPredicate<UUID, BrokerDepositPermit.Scope> fresh = (s, scope) -> active.get() && session.equals(s);
        var scope = new BrokerDepositPermit.Scope(binding, connection, owner, account, "SANDBOX", 2L);
        var issuer = permitService(now, fresh);
        assertNull(issuePermit(issuer, scope, user(), session));
        assertNull(issuePermit(issuer, scope, owner, UUID.randomUUID()));
        var issued = issuePermit(issuer, scope, owner, session);
        assertNotNull(issued);
        assertNull(issuePermit(issuer, scope, owner, session));
        String permit = issued.permit();
        String proof = issued.proof();
        assertFalse(issued.toString().contains(permit));
        assertFalse(issued.toString().contains(proof));
        assertNull(reservePermit(issuer, permit, "corrupted-proof"));
        active.set(false);
        assertNull(reservePermit(issuer, permit, proof));
        active.set(true);
        assertNull(reservePermit(permitService(now.plusSeconds(60), fresh), permit, proof));
        var gotOne = new java.util.concurrent.atomic.AtomicInteger();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var task = (java.util.concurrent.Callable<Void>) () -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                var reserved = reservePermit(issuer, permit, proof);
                if (reserved != null) {
                    assertEquals(scope, reserved);
                    gotOne.incrementAndGet();
                }
                return null;
            };
            var a = pool.submit(task);
            var b = pool.submit(task);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            a.get(8, TimeUnit.SECONDS);
            b.get(8, TimeUnit.SECONDS);
        }
        assertEquals(1, gotOne.get());
        assertNull(reservePermit(issuer, permit, proof));
    }

    @Test void onlyAFreshReservedDepositCanBeWrittenAfterBodyTransfer() {
        long owner = user();
        var session = UUID.randomUUID();
        var now = Instant.parse("2026-01-01T00:00:00Z");
        var scope = new BrokerDepositPermit.Scope(UUID.randomUUID(), UUID.randomUUID(), owner,
                UUID.randomUUID(), "SANDBOX", 2L);
        var active = new AtomicBoolean(true);
        BiPredicate<UUID, BrokerDepositPermit.Scope> fresh = (s, intent) -> active.get() && session.equals(s) && scope.equals(intent);
        var issuer = permitService(now, fresh);
        var issued = issuePermit(issuer, scope, owner, session);
        assertNotNull(issued);
        assertFalse(permitsWrite(issuer, scope));
        assertEquals(scope, reservePermit(issuer, issued.permit(), issued.proof()));
        assertTrue(permitsWrite(permitService(now.plusSeconds(59), fresh), scope));
        assertFalse(permitsWrite(permitService(now.plusSeconds(60), fresh), scope));
        assertFalse(permitsWrite(issuer, new BrokerDepositPermit.Scope(scope.depositId(), scope.connectionId(), owner,
                scope.accountId(), "PRODUCTION", scope.generation())));
        assertFalse(permitsWrite(issuer, new BrokerDepositPermit.Scope(scope.depositId(), scope.connectionId(), owner,
                scope.accountId(), scope.environment(), 3L)));
        active.set(false);
        assertFalse(permitsWrite(issuer, scope));
    }

    private static boolean permitsWrite(BrokerDepositPermit service, BrokerDepositPermit.Scope scope) {
        return onRole(() -> service.permitsWrite(scope));
    }

    private static BrokerDepositPermit permitService(Instant now, BiPredicate<UUID, BrokerDepositPermit.Scope> fresh) {
        return new BrokerDepositPermit(jdbc, Clock.fixed(now, ZoneOffset.UTC), Duration.ofSeconds(60), fresh);
    }

    private static BrokerDepositPermit.Issued issuePermit(BrokerDepositPermit service, BrokerDepositPermit.Scope scope,
                                                          long owner, UUID session) {
        return onRole(() -> service.issue(owner, session, scope));
    }

    private static BrokerDepositPermit.Scope reservePermit(BrokerDepositPermit service, String permit, String proof) {
        return onRole(() -> service.reserve(permit, proof));
    }

    private static String contend(long owner, BrokerAccountBinding.Environment environment, CountDownLatch ready, CountDownLatch go) throws Exception {
        ready.countDown();
        assertTrue(go.await(5, TimeUnit.SECONDS));
        return bind(owner, environment, X, null, "FIRST_BINDING");
    }

    private static long user() {
        return jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", UUID.randomUUID() + "@fixture.invalid").query(Long.class).single();
    }

    private static int ledgers(long owner) {
        return jdbc.sql("SELECT count(*) FROM ledger_account WHERE owner_id=:owner AND mode='BROKER'")
                .param("owner", owner).query(Integer.class).single();
    }

    private static UUID account(long owner, String environment) {
        return jdbc.sql("""
                SELECT a.id FROM ledger_account a JOIN account_ledger l ON l.account_id=a.id
                    JOIN ledger_broker_scope s ON s.ledger_id=l.id
                WHERE a.owner_id=:owner AND s.environment=:environment
                """).param("owner", owner).param("environment", environment).query(UUID.class).single();
    }

    private static UUID ledger(UUID account) {
        return jdbc.sql("SELECT id FROM account_ledger WHERE account_id=:account")
                .param("account", account).query(UUID.class).single();
    }

    private static int refs(UUID ledger) {
        return jdbc.sql("SELECT count(*) FROM ledger_broker_account_ref WHERE ledger_id=:id")
                .param("id", ledger).query(Integer.class).single();
    }

    private static BrokerAccountBinding.Environment binding(String name) {
        return BrokerAccountBinding.Environment.valueOf(name);
    }

    private static String bind(long owner, BrokerAccountBinding.Environment environment, String observed, UUID previous, String evidence) {
        return onRole(() -> new BrokerAccountBinding(jdbc, tx)
                .bind(owner, environment, observed, previous, BrokerAccountBinding.Evidence.valueOf(evidence)).name());
    }

    private static <T> T onRole(Supplier<T> command) {
        return tx.execute(status -> {
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            assertEquals("portfolio_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
            return command.get();
        });
    }
}
