package com.mikhail.portfolio.broker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.InvocationTargetException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class BrokerAuthorityTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine");
    private Object authority;
    private static final long OWNER = 43;
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach void fixture() throws Exception {
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        var jdbc = JdbcClient.create(ds);
        jdbc.sql("DROP SCHEMA IF EXISTS broker_authority CASCADE").update();
        Class<?> type;
        try { type = Class.forName("com.mikhail.portfolio.broker.BrokerAuthority"); }
        catch (ClassNotFoundException absent) { throw new AssertionError("Independent broker authority is absent", absent); }
        new ResourceDatabasePopulator(new ClassPathResource("broker-authority.sql"), new ClassPathResource("broker-authority-e53.sql")).execute(ds);
        authority = type.getConstructor(JdbcClient.class, TransactionTemplate.class, Clock.class).newInstance(jdbc,
                new TransactionTemplate(new JdbcTransactionManager(ds)), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test void pendingRevokedWrongOwnerAndWrongAccountCannotRead() {
        var session = UUID.randomUUID();
        var draft = call("begin", OWNER, session, "PRODUCTION", null);
        assertNotNull(draft);
        var account = (UUID) field(draft, "accountId");
        var deposit = (UUID) field(draft, "depositId");
        assertNull(call("begin", OWNER + 1, session, "PRODUCTION", account));
        assertNull(call("begin", OWNER, session, "SANDBOX", account));
        assertEquals(false, call("permits", "DISCOVER", draft, deposit, null));
        assertEquals(false, call("permits", "READ", draft, UUID.randomUUID(), "fixture-account"));
        assertEquals(false, call("markStored", draft));
        assertEquals(true, call("reserve", draft));
        assertEquals(false, call("reserve", draft));
        assertEquals(true, call("permits", "DEPOSIT", draft, null, null));
        assertEquals(true, call("markStored", draft));
        assertEquals(false, call("permits", "DEPOSIT", draft, null, null));
        assertEquals(true, call("permits", "DISCOVER", draft, deposit, null));
        assertEquals(false, call("activate", draft, "fixture-account"));
        assertEquals(true, call("preflight", draft, "fixture-account"));
        assertEquals(false, call("activate", draft, "other-account"));
        assertEquals(true, call("activate", draft, "fixture-account"));
        var run = call("startRead", OWNER, account);
        assertNotNull(run);
        var runId = (UUID) field(run, "runId");
        assertEquals(true, call("permits", "READ", draft, runId, "fixture-account"));
        assertEquals(false, call("permits", "READ", draft, runId, "other-account"));
        assertEquals(false, call("revoke", OWNER + 1, account));
        assertEquals(true, call("revoke", OWNER, account));
        assertEquals(false, call("permits", "READ", draft, runId, "fixture-account"));
        assertNull(call("startRead", OWNER, account));
        assertEquals(false, call("markStored", draft));
        assertEquals(false, call("activate", draft, "fixture-account"));
        var replacement = call("begin", OWNER, session, "PRODUCTION", account);
        assertNotNull(replacement);
        assertEquals(account, field(replacement, "accountId"));
        assertNotEquals(deposit, field(replacement, "depositId"));
        assertEquals(2L, field(replacement, "generation"));
        assertEquals(false, call("permits", "READ", draft, runId, "fixture-account"));
    }

    @Test void onlyAnExplicitAcquisitionGrantAuthorizesTheFixedAttempt() {
        var draft = call("begin", OWNER, UUID.randomUUID(), "SANDBOX", null);
        var account = (UUID) field(draft, "accountId");
        assertEquals(true, call("reserve", draft));
        assertEquals(true, call("markStored", draft));
        assertEquals(true, call("preflight", draft, "fixture-account"));
        assertEquals(true, call("activate", draft, "fixture-account"));
        var probe = call("startRead", OWNER, account);
        var probeId = (UUID) field(probe, "runId");
        assertEquals(false, call("permits", "IMPORT", draft, probeId, "fixture-account"));
        var query = new com.mikhail.common.broker.BrokerAcquisition.Query(NOW.minusSeconds(10),NOW,3,null,null,null,null,null,null);
        var first = ((BrokerAuthority) authority).issueImport(OWNER,account,query,0L);
        assertNotNull(first, "The owner cannot authorize a separate fixed acquisition");
        assertEquals(true, call("permits", "IMPORT", draft, first.runId(), first.digest()));
        assertEquals(false, call("permits", "READ", draft, first.runId(), first.externalRef()));
        assertEquals(false, call("permits", "IMPORT", draft, first.runId(), "0".repeat(64)));
        var second = ((BrokerAuthority) authority).issueImport(OWNER,account,query,0L);
        assertTrue(second.attempt() > first.attempt());
        assertEquals(first.scope().generation(), second.scope().generation());
        assertEquals(false, call("permits", "IMPORT", draft, first.runId(), first.digest()));
        assertEquals(true, call("permits", "IMPORT", draft, second.runId(), second.digest()));
        assertEquals(true, call("revoke", OWNER, account));
        assertEquals(false, call("permits", "IMPORT", draft, second.runId(), second.digest()));
    }

    private static Object field(Object target, String name) {
        try { return target.getClass().getMethod(name).invoke(target); }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private Object call(String name, Object... args) {
        try {
            for (var method : authority.getClass().getMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == args.length) return method.invoke(authority, args);
            }
            throw new AssertionError("Missing operation: " + name);
        } catch (InvocationTargetException error) { throw new AssertionError(error.getCause()); }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
}
