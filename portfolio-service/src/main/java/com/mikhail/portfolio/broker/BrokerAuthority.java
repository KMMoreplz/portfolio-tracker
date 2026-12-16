package com.mikhail.portfolio.broker;

import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.common.broker.BrokerScope;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/** Current authorizations live outside both business database restore sets. Never substitute either business DB. */
public final class BrokerAuthority {
    private static final String SCOPED = "deposit_id=:deposit AND account_id=:account AND owner_id=:owner AND "
            + "environment=:environment AND connection_id=:connection AND generation=:generation";
    // STORED remains non-active for ledger grants (including older binaries).
    // Only completed snapshot selection promotes the bounded draft to this representation.
    private static final String SNAPSHOT = snapshot("");
    private static final String LIVE_DRAFT = "state='STORED' AND expires_at>:now AND expires_at<'infinity'";
    private static final String SOURCE_REF = "CASE WHEN " + SNAPSHOT + " THEN probe_ref ELSE external_ref END";
    private static final String READABLE = "(state='ACTIVE' OR (" + SNAPSHOT + "))";
    private static final String GRANT_COLUMNS = "SELECT g.command,c.owner_id,c.account_id,c.environment,c.deposit_id,"
            + "c.connection_id,c.generation,c.state,c.external_ref,CASE WHEN " + snapshot("c.")
            + " THEN c.probe_ref ELSE c.external_ref END AS selected_ref ";
    private static final String CURRENT_IMPORT = """
            FROM broker_authority.import_grant g JOIN broker_authority.connection c USING (account_id)
            WHERE g.run_id=:run AND c.account_id=:account AND
            """ + "(c.state='ACTIVE' OR (" + snapshot("c.") + ")) " + """
              AND g.credential_generation=c.generation AND g.expires_at>:now
              AND NOT EXISTS (SELECT FROM broker_authority.import_grant newer
                              WHERE newer.account_id=g.account_id AND newer.attempt>g.attempt)
            """;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    private static String snapshot(String prefix) {
        return "%1$sstate='STORED' AND %1$sexpires_at='infinity' AND %1$sexternal_ref IS NOT NULL AND %1$sprobe_ref IS NOT NULL"
                .formatted(prefix);
    }

    public BrokerAuthority(JdbcClient jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.tx = Objects.requireNonNull(tx);
        this.clock = Objects.requireNonNull(clock);
    }

    public BrokerDepositPermit.Scope begin(long owner, UUID session, String env, UUID account) {
        if (owner <= 0 || session == null || (!"PRODUCTION".equals(env) && !"SANDBOX".equals(env))) return null;
        return tx.execute(status -> {
            var deposit = UUID.randomUUID();
            var connection = UUID.randomUUID();
            if (account == null) {
                var local = UUID.randomUUID();
                // A repeated initial action for this session/contour supersedes only unbound drafts.
                jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,0))")
                        .param("key", "broker-initial:" + owner + ':' + env).query((row, i) -> true).single();
                jdbc.sql("""
                        UPDATE broker_authority.connection SET state='REVOKED'
                        WHERE owner_id=:owner AND environment=:environment AND state IN ('PENDING','RESERVED','STORED') AND external_ref IS NULL
                        """).param("owner", owner).param("environment", env).update();
                jdbc.sql("""
                        INSERT INTO broker_authority.connection(account_id,owner_id,environment,connection_id,deposit_id,
                            session_ref,generation,state,expires_at)
                        VALUES (:account,:owner,:environment,:connection,:deposit,:session,1,'PENDING',:expires)
                        """).param("account", local).param("owner", owner).param("environment", env).param("connection", connection)
                        .param("deposit", deposit).param("session", session).param("expires", now().plusMinutes(15)).update();
                return new BrokerDepositPermit.Scope(deposit, connection, owner, local, env, 1);
            }
            return jdbc.sql("""
                    UPDATE broker_authority.connection SET connection_id=:connection, deposit_id=:deposit,
                        generation=generation+1, state='PENDING', session_ref=:session, expires_at=:expires, probe_ref=NULL
                    WHERE account_id=:account AND owner_id=:owner AND environment=:environment
                      AND (external_ref IS NOT NULL OR session_ref=:session)
                    RETURNING generation
                    """).param("connection", connection).param("deposit", deposit).param("session", session)
                    .param("expires", now().plusMinutes(15)).param("account", account).param("owner", owner)
                    .param("environment", env).query(Long.class).optional()
                    .map(g -> new BrokerDepositPermit.Scope(deposit, connection, owner, account, env, g)).orElse(null);
        });
    }

    public boolean pending(UUID session, BrokerDepositPermit.Scope scope) {
        return scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                + " AND state IN ('PENDING','RESERVED') AND session_ref=:session AND expires_at>:now)", scope)
                .param("session", session).param("now", now()).query(Boolean.class).single();
    }

    public BrokerDepositPermit.Scope draft(long owner, UUID session, UUID deposit) {
        return jdbc.sql("""
                SELECT account_id, environment, connection_id,generation FROM broker_authority.connection
                WHERE owner_id=:owner AND session_ref=:session AND deposit_id=:deposit AND state IN ('PENDING','RESERVED','STORED','ACTIVE')
                  AND (state='ACTIVE' OR expires_at>:now)
                """).param("owner", owner).param("session", session).param("deposit", deposit).param("now", now())
                .query((r,i) -> new BrokerDepositPermit.Scope(deposit,r.getObject("connection_id",UUID.class),owner,
                        r.getObject("account_id",UUID.class),r.getString("environment"),r.getLong("generation"))).optional().orElse(null);
    }

    public boolean reserve(BrokerDepositPermit.Scope scope) {
        return scoped("UPDATE broker_authority.connection SET state='RESERVED' WHERE " + SCOPED
                        + " AND state='PENDING' AND expires_at>:now", scope).param("now", now()).update() == 1;
    }

    public boolean markStored(BrokerDepositPermit.Scope scope) {
        return scoped("UPDATE broker_authority.connection SET state='STORED' WHERE " + SCOPED
                        + " AND state IN ('RESERVED','STORED') AND expires_at>:now AND expires_at<'infinity'", scope)
                .param("now", now()).update() == 1;
    }

    public boolean activate(BrokerDepositPermit.Scope scope, String ref) {
        if (ref == null || ref.isBlank()) return false;
        return scoped("UPDATE broker_authority.connection SET state='ACTIVE', external_ref=:ref WHERE " + SCOPED
                        + " AND probe_ref=:ref AND ((" + LIVE_DRAFT + ") OR (" + SNAPSHOT + "))", scope)
                .param("ref", ref).param("now", now()).update() == 1;
    }

    boolean allowSnapshot(BrokerDepositPermit.Scope scope, String ref) {
        return scoped("UPDATE broker_authority.connection SET expires_at='infinity' WHERE " + SCOPED
                        + " AND external_ref IS NOT NULL AND probe_ref=:ref AND (" + LIVE_DRAFT + ")", scope)
                .param("ref", ref).param("now", now()).update() == 1;
    }

    String snapshotRef(BrokerDepositPermit.Scope scope) {
        return scoped("SELECT probe_ref FROM broker_authority.connection WHERE " + SCOPED + " AND " + SNAPSHOT, scope)
                .query(String.class).optional().orElse(null);
    }

    boolean activeRef(BrokerDepositPermit.Scope scope, String ref) {
        return scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                + " AND state='ACTIVE' AND external_ref=:ref)", scope).param("ref", ref).query(Boolean.class).single();
    }

    String finishSelection(BrokerDepositPermit.Scope scope, String ref, java.util.function.Supplier<String> finish) {
        return tx.execute(status -> {
            // No remote calls while holding this lock. Serialize ledger binding / snapshot grant with revoke and supersession.
            if (scoped("SELECT account_id FROM broker_authority.connection WHERE " + SCOPED
                            + " AND probe_ref=:ref AND ((" + LIVE_DRAFT + ") OR (" + SNAPSHOT + ")) FOR UPDATE", scope)
                    .param("ref", ref).param("now", now()).query(UUID.class).optional().isEmpty()) return "REVIEW_REQUIRED";
            return finish.get();
        });
    }

    public boolean active(BrokerDepositPermit.Scope scope) {
        return scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                + " AND state='ACTIVE')", scope).query(Boolean.class).single();
    }

    public boolean reconnecting(BrokerDepositPermit.Scope scope) {
        return scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                + " AND external_ref IS NOT NULL)", scope).query(Boolean.class).single();
    }

    public boolean preflight(BrokerDepositPermit.Scope scope, String ref) {
        return scoped("UPDATE broker_authority.connection SET probe_ref=:ref WHERE " + SCOPED
                        + " AND " + LIVE_DRAFT, scope)
                .param("ref", ref).param("now", now()).update() == 1;
    }

    public boolean continuity(BrokerDepositPermit.Scope scope, String ref) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM broker_authority.continuity_evidence
                WHERE deposit_id=:deposit AND account_id=:account AND generation=:generation AND external_ref=:ref AND expires_at>:now)
                """).param("deposit", scope.depositId()).param("account", scope.accountId()).param("generation", scope.generation())
                .param("ref", ref).param("now", now()).query(Boolean.class).single();
    }

    public java.util.List<Account> accounts(long owner) {
        return jdbc.sql("SELECT account_id,environment,CASE WHEN " + SNAPSHOT + " THEN 'SNAPSHOT_ONLY' ELSE state END"
                + ", CASE WHEN " + READABLE + " THEN deposit_id END FROM broker_authority.connection"
                + " WHERE owner_id=:owner AND external_ref IS NOT NULL ORDER BY account_id")
                .param("owner", owner).query((r,i) -> new Account(r.getObject(1,UUID.class), r.getString(2), r.getString(3),
                        r.getObject(4,UUID.class))).list();
    }

    public boolean permits(String action, BrokerDepositPermit.Scope scope, UUID request, String ref) {
        if (scope == null || action == null) return false;
        var now = now();
        return switch (action) {
            case "DEPOSIT" -> scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                    + " AND state='RESERVED' AND expires_at>:now)", scope).param("now", now).query(Boolean.class).single();
            case "DISCOVER" -> scope.depositId().equals(request) && scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                    + " AND " + LIVE_DRAFT + ")", scope).param("now", now).query(Boolean.class).single();
            case "PROBE" -> scope.depositId().equals(request) && ref != null && scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                    + " AND probe_ref=:ref AND " + LIVE_DRAFT + ")", scope)
                    .param("ref", ref).param("now", now).query(Boolean.class).single();
            case "ROTATE" -> active(scope);
            case "PORTFOLIO" -> scope.depositId().equals(request) && ref != null
                    && scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED
                    + " AND ((state='ACTIVE' AND external_ref=:ref) OR (" + SNAPSHOT + " AND probe_ref=:ref)))", scope)
                    .param("ref", ref).query(Boolean.class).single();
            case "READ" -> request != null && ref != null && scoped("SELECT EXISTS (SELECT 1 FROM broker_authority.connection WHERE " + SCOPED + " " + """
                    AND state='ACTIVE' AND external_ref=:ref AND EXISTS (
                        SELECT 1 FROM broker_authority.read_grant g
                        WHERE g.run_id=:run AND g.account_id=:account AND g.generation=:generation AND g.expires_at>:now))
                    """, scope).param("ref", ref).param("run", request).param("now", now).query(Boolean.class).single();
            case "IMPORT" -> request != null && com.mikhail.common.events.BrokerImportV1.hex(ref)
                    && currentGrant(jdbc.sql(GRANT_COLUMNS + CURRENT_IMPORT + " AND g.context_digest=:digest")
                            .param("account",scope.accountId()).param("run",request).param("now",now).param("digest",ref))
                            .filter(command -> command.scope().equals(BrokerConnections.wire(scope)) && command.digest().equals(ref)).isPresent();
            default -> false;
        };
    }

    public BrokerDepositPermit.Scope activeScope(long owner, UUID account) {
        return jdbc.sql("""
                SELECT deposit_id, connection_id, environment, generation FROM broker_authority.connection
                WHERE account_id=:account AND owner_id=:owner AND state='ACTIVE'
                """).param("account", account).param("owner", owner)
                .query((r,i) -> new BrokerDepositPermit.Scope(r.getObject(1,UUID.class), r.getObject(2,UUID.class),
                        owner, account, r.getString(3), r.getLong(4))).optional().orElse(null);
    }

    /** The selected source, separate from the historical ledger binding. */
    PortfolioScope portfolioScope(long owner, UUID account, boolean allowSnapshotOnly) {
        return jdbc.sql("SELECT deposit_id, connection_id, environment, generation, "
                + (allowSnapshotOnly ? SOURCE_REF : "external_ref")
                + " FROM broker_authority.connection WHERE account_id=:account AND owner_id=:owner AND (state='ACTIVE'"
                + (allowSnapshotOnly ? " OR (" + SNAPSHOT + ")" : "") + ")").param("account", account).param("owner", owner)
                .query((r,i) -> new PortfolioScope(new BrokerDepositPermit.Scope(r.getObject(1,UUID.class),
                        r.getObject(2,UUID.class),owner,account,r.getString(3),r.getLong(4)),r.getString(5)))
                .optional().orElse(null);
    }

    record PortfolioScope(BrokerDepositPermit.Scope scope, String ref) {}

    boolean currentSource(PortfolioScope selected) {
        return permits("PORTFOLIO",selected.scope(),selected.scope().depositId(),selected.ref());
    }

    <T> T withinSource(long owner, UUID account, UUID deposit, T denied,
                       java.util.function.Function<PortfolioScope,T> action) {
        return tx.execute(status -> {
            if (jdbc.sql("SELECT account_id FROM broker_authority.connection WHERE account_id=:account AND owner_id=:owner FOR UPDATE")
                    .param("account",account).param("owner",owner).query(UUID.class).optional().isEmpty()) return denied;
            var selected=portfolioScope(owner,account,true);
            return selected!=null && selected.scope().depositId().equals(deposit) ? action.apply(selected) : denied;
        });
    }

    public Run startRead(long owner, UUID account) {
        return tx.execute(status -> {
            var selected = jdbc.sql("""
                    SELECT deposit_id, connection_id, environment, generation, external_ref FROM broker_authority.connection
                    WHERE account_id=:account AND owner_id=:owner AND state='ACTIVE' FOR UPDATE
                    """).param("account", account).param("owner", owner)
                    .query((r,i) -> new Run(UUID.randomUUID(), new BrokerDepositPermit.Scope(r.getObject("deposit_id",UUID.class),
                            r.getObject("connection_id",UUID.class),owner,account,r.getString("environment"),r.getLong("generation")),
                            r.getString("external_ref"))).optional().orElse(null);
            if (selected == null) return null;
            jdbc.sql("""
                    INSERT INTO broker_authority.read_grant(run_id,account_id,generation,expires_at) VALUES (:run,:account,:generation,:expires)
                    """).param("run", selected.runId()).param("account", account).param("generation", selected.scope().generation())
                    .param("expires", now().plusMinutes(2)).update();
            return selected;
        });
    }

    /** Trusted server entry only. Allocates a new E4 attempt without changing the credential generation. */
    public BrokerAcquisition issueImport(long owner, UUID account, BrokerAcquisition.Query query, long knownLocalFence) {
        return issue(owner,account,query,knownLocalFence,false,null,ignored -> false);
    }

    /** The owner path resumes the locked newest grant unless the local job is finished. */
    BrokerAcquisition issue(long owner,UUID account,BrokerAcquisition.Query query,long knownLocalFence,boolean sourceOnly,UUID selection,
                            java.util.function.Predicate<UUID> unfinished) {
        return tx.execute(status -> {
            var c=jdbc.sql("SELECT deposit_id,connection_id,environment,generation," + SOURCE_REF
                    + " FROM broker_authority.connection WHERE account_id=:account AND owner_id=:owner AND "
                    + (sourceOnly ? READABLE : "state='ACTIVE'") + " FOR UPDATE").param("account",account).param("owner",owner)
                    .query((r,i) -> new Run(UUID.randomUUID(),new BrokerDepositPermit.Scope(r.getObject(1,UUID.class),
                            r.getObject(2,UUID.class),owner,account,r.getString(3),r.getLong(4)),r.getString(5)))
                    .optional().orElse(null);
            if (c==null || selection!=null && !selection.equals(c.scope().depositId())) return null;
            var active=jdbc.sql("""
                    SELECT command FROM broker_authority.import_grant WHERE account_id=:account
                    AND attempt=(SELECT max(attempt) FROM broker_authority.import_grant WHERE account_id=:account)
                    AND credential_generation=:cred AND expires_at>:now
                    """).param("account",account).param("cred",c.scope().generation()).param("now",now())
                    .query(String.class).optional().map(BrokerAcquisition::decode);
            var wire=BrokerConnections.wire(c.scope());
            var existing=active.filter(command -> command.sourceOnly()==sourceOnly && command.scope().equals(wire)
                    && c.ref().equals(command.externalRef()));
            if (existing.isPresent() && unfinished.test(existing.orElseThrow().runId())) return existing.orElseThrow();
            long previous=jdbc.sql("SELECT coalesce(max(attempt),0) FROM broker_authority.import_grant WHERE account_id=:account")
                    .param("account",account).query(Long.class).single();
            var command=new BrokerAcquisition(c.runId(),Math.incrementExact(Math.max(previous,knownLocalFence)),
                    wire,c.ref(),query,sourceOnly);
            jdbc.sql("""
                    INSERT INTO broker_authority.import_grant(run_id,account_id,attempt,credential_generation,context_digest,command,expires_at)
                    VALUES (:run,:account,:attempt,:credential,:context,:command,:expires)
                    """).param("run",command.runId()).param("account",account).param("attempt",command.attempt())
                    .param("credential",c.scope().generation()).param("context",command.digest()).param("command",command.encode())
                    .param("expires",now().plusMinutes(15)).update();
            return command;
        });
    }

    public BrokerAcquisition currentImport(long owner, UUID account, UUID run) {
        return currentGrant(jdbc.sql(GRANT_COLUMNS + CURRENT_IMPORT + " AND c.owner_id=:owner")
                .param("run",run).param("account",account).param("owner",owner).param("now",now())).orElse(null);
    }

    private java.util.Optional<BrokerAcquisition> currentGrant(JdbcClient.StatementSpec statement) {
        return statement.<java.util.Optional<BrokerAcquisition>>query((r,i) -> {
            var command=BrokerAcquisition.decode(r.getString("command"));
            var scope=new BrokerScope(r.getObject("deposit_id",UUID.class),r.getObject("connection_id",UUID.class),
                    r.getLong("owner_id"),r.getObject("account_id",UUID.class),r.getString("environment"),r.getLong("generation"));
            var ref=command.sourceOnly() ? r.getString("selected_ref") :
                    "ACTIVE".equals(r.getString("state")) ? r.getString("external_ref") : null;
            return command.scope().equals(scope) && command.externalRef().equals(ref)
                    ? java.util.Optional.of(command) : java.util.Optional.empty();
        }).optional().flatMap(java.util.function.Function.identity());
    }

    /** Serialize the Portfolio effect against the authority-side revoke/reconnect/next attempt. */
    public <T> T withinImport(UUID account, UUID run, long attempt, String digest, T denied, java.util.function.Supplier<T> action) {
        return tx.execute(status -> {
            // Acquire the connection lock first, then take a fresh READ COMMITTED statement snapshot of the grant.
            // A revoke/new grant that won the lock must be visible to the second statement.
            if (jdbc.sql("SELECT account_id FROM broker_authority.connection WHERE account_id=:account FOR UPDATE")
                    .param("account",account).query(UUID.class).optional().isEmpty()) return denied;
            var allowed=currentGrant(jdbc.sql(GRANT_COLUMNS + CURRENT_IMPORT + " AND g.context_digest=:digest AND g.attempt=:attempt")
                    .param("run",run).param("account",account).param("now",now()).param("digest",digest).param("attempt",attempt))
                    .filter(command -> command.attempt()==attempt && command.runId().equals(run) && command.digest().equals(digest)).isPresent();
            return allowed ? action.get() : denied;
        });
    }

    public boolean revoke(long owner, UUID account) {
        return jdbc.sql("UPDATE broker_authority.connection SET state='REVOKED' WHERE account_id=:account AND owner_id=:owner")
                .param("account", account).param("owner", owner).update() == 1;
    }

    private JdbcClient.StatementSpec scoped(String sql, BrokerDepositPermit.Scope s) {
        return jdbc.sql(sql).param("deposit", s.depositId()).param("account", s.accountId()).param("owner", s.ownerId())
                .param("environment", s.environment()).param("connection", s.connectionId()).param("generation", s.generation());
    }

    private OffsetDateTime now() { return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    public record Account(UUID accountId, String environment, String state, UUID selection) {}
    public record Run(UUID runId, BrokerDepositPermit.Scope scope, String ref) {
        @Override public String toString() { return "BrokerReadGrant"; }
    }
}
