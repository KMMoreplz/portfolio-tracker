package com.mikhail.portfolio.broker;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.UUID;

/** Internal ledger command. A trusted portfolio caller must resolve the owner and evidence, never deserialize them from a request. */
public final class BrokerAccountBinding {
    private static final String BROKER = "T_INVEST";
    private static final String LEDGERS = """
            FROM ledger_account a JOIN account_ledger l ON l.account_id=a.id
                 JOIN ledger_broker_scope s ON s.ledger_id=l.id
            WHERE a.owner_id=:owner AND s.broker=:broker AND s.environment=:environment
            """;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    public BrokerAccountBinding(JdbcClient jdbc, TransactionTemplate transaction) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transaction = Objects.requireNonNull(transaction);
    }

    public Result bind(long owner, Environment environment, String observedRef, UUID accountId, Evidence evidence) {
        Objects.requireNonNull(environment);
        Objects.requireNonNull(evidence);
        if (owner <= 0 || observedRef == null || observedRef.isBlank()) return Result.REVIEW_REQUIRED;
        return transaction.execute(status -> {
            // A waiting binder must see the previous commit after it acquires the lock.
            if (!"read committed".equals(jdbc.sql("SHOW transaction_isolation").query(String.class).single())) {
                throw new IllegalStateException("Broker binding requires read committed isolation");
            }
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:scope, 0))")
                    .param("scope", "portfolio-broker-binding:" + owner + ':' + BROKER + ':' + environment)
                    .query((row, number) -> Boolean.TRUE).single();
            return apply(owner, environment, observedRef, accountId, evidence);
        });
    }

    private Result apply(long owner, Environment environment, String observedRef, UUID accountId, Evidence evidence) {
        if (evidence == Evidence.CONTINUITY_CONFIRMED || evidence == Evidence.UNVERIFIED) {
            if (accountId == null) return Result.REVIEW_REQUIRED;
            var existing = scoped("SELECT l.id " + LEDGERS + " AND a.id=:account", owner, environment)
                    .param("account", accountId).query(UUID.class).optional();
            if (existing.isEmpty()) return Result.NOT_VISIBLE;
            UUID ledger = existing.orElseThrow();
            if (evidence != Evidence.CONTINUITY_CONFIRMED || refConflicts(owner, environment, observedRef, ledger)) {
                return Result.REVIEW_REQUIRED;
            }
            addRef(ledger, observedRef);
            return Result.BOUND;
        }
        if (evidence == Evidence.FIRST_BINDING) {
            // Same server-reserved account and same persisted ref: resume after an unacknowledged activation.
            if (accountId != null && scoped("SELECT EXISTS (SELECT 1 " + LEDGERS + """
                    AND a.id=:account AND EXISTS (SELECT 1 FROM ledger_broker_account_ref r
                        WHERE r.ledger_id=l.id AND r.external_account_ref=:ref))
                    """, owner, environment).param("account", accountId).param("ref", observedRef).query(Boolean.class).single()) {
                return Result.BOUND;
            }
            if (scoped("SELECT EXISTS (SELECT 1 " + LEDGERS + ")", owner, environment).query(Boolean.class).single()) {
                return Result.REVIEW_REQUIRED;
            }
        } else if (evidence != Evidence.DISTINCT_ACCOUNT_CONFIRMED || refConflicts(owner, environment, observedRef, null)) {
            return Result.REVIEW_REQUIRED;
        }
        var account = accountId == null ? UUID.randomUUID() : accountId;
        var ledger = UUID.randomUUID();
        int created = jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'BROKER') ON CONFLICT DO NOTHING")
                .param("id", account).param("owner", owner).update();
        if (created != 1) return Result.REVIEW_REQUIRED;
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", ledger).param("account", account).update();
        jdbc.sql("INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES (:id, :broker, :environment)")
                .param("id", ledger).param("broker", BROKER).param("environment", environment.name()).update();
        addRef(ledger, observedRef);
        return Result.BOUND;
    }

    boolean hasLedger(long owner, Environment environment, UUID accountId) {
        return scoped("SELECT EXISTS (SELECT 1 " + LEDGERS + " AND a.id=:account)", owner, environment)
                .param("account", accountId).query(Boolean.class).single();
    }

    private boolean refConflicts(long owner, Environment environment, String ref, UUID permittedLedger) {
        var sql = "SELECT EXISTS (SELECT 1 " + LEDGERS + """
                AND EXISTS (SELECT 1 FROM ledger_broker_account_ref r WHERE r.ledger_id=l.id AND r.external_account_ref=:ref)
                """ + (permittedLedger == null ? ")" : " AND l.id<>:permitted)");
        var query = scoped(sql, owner, environment).param("ref", ref);
        if (permittedLedger != null) query = query.param("permitted", permittedLedger);
        return query.query(Boolean.class).single();
    }

    private JdbcClient.StatementSpec scoped(String sql, long owner, Environment environment) {
        return jdbc.sql(sql).param("owner", owner).param("broker", BROKER).param("environment", environment.name());
    }

    private void addRef(UUID ledger, String ref) {
        jdbc.sql("INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES (:id, :ref) ON CONFLICT DO NOTHING")
                .param("id", ledger).param("ref", ref).update();
    }

    public enum Environment { PRODUCTION, SANDBOX }
    public enum Evidence { FIRST_BINDING, CONTINUITY_CONFIRMED, DISTINCT_ACCOUNT_CONFIRMED, UNVERIFIED }
    public enum Result { BOUND, NOT_VISIBLE, REVIEW_REQUIRED }
}
