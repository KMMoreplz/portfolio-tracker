package com.mikhail.portfolio.broker;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

/** Internal issuer for credential:deposit only. Neither boundary is wired without trusted session and workload adapters. */
public final class BrokerDepositPermit {
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final JdbcClient jdbc;
    private final Clock clock;
    private final Duration lifetime;
    private final BiPredicate<UUID, Scope> currentSessionAndIntent;
    private final SecureRandom random = new SecureRandom();

    public BrokerDepositPermit(JdbcClient jdbc, Clock clock, Duration lifetime,
                               BiPredicate<UUID, Scope> currentSessionAndIntent) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.clock = Objects.requireNonNull(clock);
        this.lifetime = Objects.requireNonNull(lifetime);
        if (lifetime.isNegative() || lifetime.isZero()) throw new IllegalArgumentException("Expected a positive permit lifetime");
        this.currentSessionAndIntent = Objects.requireNonNull(currentSessionAndIntent);
    }

    /** The caller derives owner and sessionRef from authentication and scope from the server-owned pending intent. */
    public Issued issue(long owner, UUID sessionRef, Scope scope) {
        if (scope == null || scope.ownerId() != owner || sessionRef == null || !currentSessionAndIntent.test(sessionRef, scope)) {
            return null;
        }
        var issued = new Issued(code(), code());
        int created = jdbc.sql("""
                INSERT INTO broker_deposit_permit (deposit_id,connection_id,owner_id,account_id,environment,
                    generation,session_ref,permit_digest,proof_digest,expires_at)
                VALUES (:deposit,:connection,:owner,:account,:environment,:generation,:session,:permit,:proof,:expiry)
                ON CONFLICT DO NOTHING
                """).param("deposit", scope.depositId()).param("connection", scope.connectionId())
                .param("owner", owner).param("account", scope.accountId()).param("environment", scope.environment())
                .param("generation", scope.generation()).param("session", sessionRef).param("permit", digest(issued.permit()))
                .param("proof", digest(issued.proof())).param("expiry", now().plus(lifetime)).update();
        return created == 1 ? issued : null;
    }

    /** Called only after authenticating the dedicated broker-sync workload. No positive authorization is cached. */
    public Scope reserve(String permit, String proof) {
        if (!valid(permit) || !valid(proof)) return null;
        var permitDigest = digest(permit);
        var proofDigest = digest(proof);
        var pending = jdbc.sql("""
                SELECT deposit_id,connection_id,owner_id,account_id,environment,generation,session_ref
                FROM broker_deposit_permit
                WHERE permit_digest=:permit AND proof_digest=:proof AND reserved_at IS NULL AND expires_at>:now
                """).param("permit", permitDigest).param("proof", proofDigest).param("now", now())
                .query((row, i) -> new Pending(row.getObject("session_ref", UUID.class), new Scope(
                        row.getObject("deposit_id", UUID.class), row.getObject("connection_id", UUID.class),
                        row.getLong("owner_id"), row.getObject("account_id", UUID.class), row.getString("environment"),
                        row.getLong("generation")))).optional().orElse(null);
        if (pending == null || !currentSessionAndIntent.test(pending.session(), pending.scope())) return null;
        int reserved = jdbc.sql("""
                UPDATE broker_deposit_permit SET reserved_at=:now
                WHERE permit_digest=:permit AND proof_digest=:proof AND reserved_at IS NULL AND expires_at>:now
                """).param("permit", permitDigest).param("proof", proofDigest).param("now", now()).update();
        return reserved == 1 ? pending.scope() : null;
    }

    /** Recheck after body transfer and before committing an envelope; this does not authorize discovery or a run. */
    public boolean permitsWrite(Scope scope) {
        if (scope == null) return false;
        var reservation = jdbc.sql("""
                SELECT session_ref, expires_at FROM broker_deposit_permit
                WHERE deposit_id=:deposit AND connection_id=:connection AND owner_id=:owner AND account_id=:account
                  AND environment=:environment AND generation=:generation AND reserved_at IS NOT NULL AND expires_at>:now
                """).param("deposit", scope.depositId()).param("connection", scope.connectionId())
                .param("owner", scope.ownerId()).param("account", scope.accountId()).param("environment", scope.environment())
                .param("generation", scope.generation()).param("now", now())
                .query((row, i) -> new Reservation(row.getObject("session_ref", UUID.class),
                        row.getObject("expires_at", OffsetDateTime.class))).optional();
        return reservation.filter(r -> currentSessionAndIntent.test(r.session(), scope) && now().isBefore(r.expiresAt())).isPresent();
    }

    private OffsetDateTime now() { return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private static boolean valid(String value) { return value != null && CODE.matcher(value).matches(); }

    private String code() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } finally {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    private static byte[] digest(String code) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Deposit permit hashing is unavailable");
        }
    }

    public record Scope(UUID depositId, UUID connectionId, long ownerId, UUID accountId, String environment, long generation) {
        public Scope {
            Objects.requireNonNull(depositId);
            Objects.requireNonNull(connectionId);
            Objects.requireNonNull(accountId);
            if (ownerId <= 0 || generation <= 0 || (!"SANDBOX".equals(environment) && !"PRODUCTION".equals(environment))) {
                throw new IllegalArgumentException("Invalid deposit scope");
            }
        }
        @Override public String toString() { return "DepositScope"; }
    }

    public record Issued(String permit, String proof) {
        @Override public String toString() { return "IssuedDepositPermit"; }
    }

    private record Pending(UUID session, Scope scope) {}
    private record Reservation(UUID session, OffsetDateTime expiresAt) {}
}
