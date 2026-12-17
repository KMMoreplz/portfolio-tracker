package com.mikhail.brokersync.credentials;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.brokersync.tinvest.TInvestOperationsClient;
import com.mikhail.common.broker.BrokerAcquisition;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/** Internal credential boundary. No Spring bean or public route is enabled without an authority and key service. */
public final class BrokerCredentialVault {
    private static final int FORMAT = 1;
    private static final String SCOPED = """
            deposit_id=:deposit AND connection_id=:connection AND owner_id=:owner AND account_id=:account
              AND environment=:environment AND generation=:generation
            """;
    private final JdbcClient jdbc;
    private final Authority authority;
    private final WrappingKeys keys;
    private final SecureRandom rng = new SecureRandom();

    public BrokerCredentialVault(JdbcClient jdbc, Authority authority, WrappingKeys keys) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.authority = Objects.requireNonNull(authority);
        this.keys = Objects.requireNonNull(keys);
    }

    /** Transfers ownership of the supplied buffer to the vault, which clears it before returning. */
    public DepositResult deposit(Scope scope, byte[] token) {
        if (token == null) throw failure(Code.INVALID_INPUT);
        byte[] dek = null;
        try {
            if (token.length == 0) throw failure(Code.INVALID_INPUT);
            require(Action.DEPOSIT, scope, null, null);
            var existing = find(scope);
            if (existing != null) return DepositResult.ALREADY_STORED;
            dek = new byte[32];
            byte[] nonce = new byte[12];
            rng.nextBytes(dek);
            rng.nextBytes(nonce);
            byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, scope, dek, nonce, token);
            String version = activeVersion(scope.environment());
            byte[] wrapped = wrap(scope.environment(), version, dek);
            require(Action.DEPOSIT, scope, null, null);
            int changed = jdbc.sql("""
                    INSERT INTO broker_sync.credential_envelope
                        (deposit_id,connection_id,owner_id,account_id,environment,generation,format,key_version,wrapped_dek,nonce,ciphertext)
                    VALUES (:deposit,:connection,:owner,:account,:environment,:generation,:format,:version,:wrapped,:nonce,:ciphertext)
                    ON CONFLICT DO NOTHING
                    """).param("deposit", scope.depositId()).param("connection", scope.connectionId())
                    .param("owner", scope.ownerId()).param("account", scope.accountId())
                    .param("environment", scope.environment().name()).param("generation", scope.generation())
                    .param("format", FORMAT).param("version", version).param("wrapped", wrapped)
                    .param("nonce", nonce).param("ciphertext", ciphertext).update();
            if (changed == 1) return DepositResult.STORED;
            if (find(scope) != null) return DepositResult.ALREADY_STORED;
            throw failure(Code.DENIED);
        } catch (DataAccessException storage) {
            throw failure(Code.STORAGE_UNAVAILABLE);
        } finally {
            clear(token);
            clear(dek);
        }
    }

    /** Only the authenticated portfolio workload may ask for the presence of its exact scoped envelope. */
    public boolean stored(Scope scope) {
        try { return find(scope) != null; }
        catch (DataAccessException failure) { throw failure(Code.STORAGE_UNAVAILABLE); }
    }

    /** Rewrap the existing DEK; updating the key label and revision is a single CAS. */
    public RotationResult rotateCurrent(Scope scope) {
        require(Action.ROTATE, scope, null, null);
        try { return rotate(scope, load(scope).revision()); }
        catch (DataAccessException failure) { throw failure(Code.STORAGE_UNAVAILABLE); }
    }

    public RotationResult rotate(Scope scope, long expectedRevision) {
        byte[] dek = null;
        try {
            require(Action.ROTATE, scope, null, null);
            var row = load(scope);
            if (row.revision() != expectedRevision) return RotationResult.STALE;
            String version = activeVersion(scope.environment());
            if (version.equals(row.keyVersion())) return RotationResult.ALREADY_CURRENT;
            dek = unwrap(scope.environment(), row);
            byte[] wrapped = wrap(scope.environment(), version, dek);
            require(Action.ROTATE, scope, null, null);
            int changed = scoped("""
                    UPDATE broker_sync.credential_envelope SET key_version=:version,wrapped_dek=:wrapped,revision=revision+1
                    WHERE revision=:revision AND
                    """ + SCOPED, scope).param("version", version).param("wrapped", wrapped)
                    .param("revision", expectedRevision).update();
            return changed == 1 ? RotationResult.ROTATED : RotationResult.STALE;
        } catch (DataAccessException storage) {
            throw failure(Code.STORAGE_UNAVAILABLE);
        } finally {
            clear(dek);
        }
    }

    /** This hands back a transport observation, not permission to stage, publish, or apply it. */
    public TInvestOperationsClient.CursorRead readOperations(Scope scope, UUID runId, TInvestOperationsClient client,
                                                            TInvestOperationsClient.Query query) {
        Objects.requireNonNull(scope);
        Objects.requireNonNull(query);
        if (!scope.environment().name().equals(Objects.requireNonNull(client).environment().name())) throw failure(Code.DENIED);
        String account = query.accountId();
        return withSecret(Action.READ, scope, runId, account, plaintext -> client.readAuthorized(query,
                new String(plaintext, StandardCharsets.UTF_8), () -> require(Action.READ, scope, runId, account)));
    }

    /** The grant is for this exact query and attempt, not the E5.2 read-check grant. */
    public TInvestOperationsClient.SourcePage readImportPage(BrokerAcquisition command, String cursor,
                                                            TInvestOperationsClient client) {
        var scope = importScope(command);
        if (!scope.environment().name().equals(client.environment().name())) throw failure(Code.DENIED);
        var q = command.query();
        var query = new TInvestOperationsClient.Query(command.externalRef(),q.from(),q.to(),q.limit(),
                new TInvestOperationsClient.Filters(q.instrument(),q.types(),q.state(),q.withoutCommissions(),
                        q.withoutTrades(),q.withoutOvernights()));
        return withSecret(Action.IMPORT, scope, command.runId(), command.digest(), plaintext -> client.readPage(query, cursor,
                new String(plaintext, StandardCharsets.UTF_8), () -> requireImport(command)));
    }

    public void requireImport(BrokerAcquisition command) {
        require(Action.IMPORT, importScope(command), command.runId(), command.digest());
    }

    private Scope importScope(BrokerAcquisition command) {
        var s = command.scope();
        return new Scope(s.depositId(),s.connectionId(),s.ownerId(),s.accountId(),Environment.valueOf(s.environment()),s.generation());
    }

    public void probeOperations(Scope scope, UUID runId, String account, TInvestOperationsClient client) {
        var action = runId == null ? Action.PROBE : Action.READ;
        var request = runId == null ? scope.depositId() : runId;
        if (!scope.environment().name().equals(client.environment().name()) || account == null || account.isBlank()) throw failure(Code.DENIED);
        withSecret(action, scope, request, account, plaintext -> {
            client.probeOperations(account, new String(plaintext, StandardCharsets.UTF_8), () -> require(action, scope, request, account));
            return null;
        });
    }

    public BrokerPortfolio readPortfolio(Scope scope, String account, TInvestOperationsClient client) {
        if (!scope.environment().name().equals(client.environment().name()) || account == null || account.isBlank()) {
            throw failure(Code.DENIED);
        }
        return withSecret(Action.PORTFOLIO, scope, scope.depositId(), account, plaintext -> client.readPortfolio(account,
                new String(plaintext, StandardCharsets.UTF_8), () -> require(Action.PORTFOLIO, scope, scope.depositId(), account)));
    }

    /** A separate, pending-connection permission; discovery does not authorize an operations run. */
    public List<String> discoverAccounts(Scope scope, UUID requestId, TInvestOperationsClient client) {
        Objects.requireNonNull(scope);
        if (!scope.environment().name().equals(Objects.requireNonNull(client).environment().name())) throw failure(Code.DENIED);
        return withSecret(Action.DISCOVER, scope, requestId, null, plaintext -> client.listReadableAccounts(
                new String(plaintext, StandardCharsets.UTF_8), () -> require(Action.DISCOVER, scope, requestId, null)));
    }

    /** In-process fixture seam. The consumer must not retain the plaintext. */
    void useForRead(Scope scope, UUID runId, String externalAccountId, Consumer<byte[]> consumer) {
        Objects.requireNonNull(consumer);
        withSecret(Action.READ, scope, runId, externalAccountId, plaintext -> {
            consumer.accept(plaintext);
            return null;
        });
    }

    private <T> T withSecret(Action action, Scope scope, UUID requestId, String externalAccountId, Function<byte[], T> consumer) {
        if (requestId == null || (action == Action.READ && (externalAccountId == null || externalAccountId.isBlank()))) {
            throw failure(Code.INVALID_INPUT);
        }
        byte[] dek = null;
        byte[] plaintext = null;
        try {
            require(action, scope, requestId, externalAccountId);
            var row = load(scope);
            require(action, scope, requestId, externalAccountId);
            dek = unwrap(scope.environment(), row);
            plaintext = crypt(Cipher.DECRYPT_MODE, scope, dek, row.nonce(), row.ciphertext());
            require(action, scope, requestId, externalAccountId);
            try {
                return consumer.apply(plaintext);
            } catch (VaultFailure denied) {
                throw denied;
            } catch (TInvestOperationsClient.ReadFailure source) {
                if (action == Action.IMPORT) throw source;
                throw failure(Code.READ_FAILED);
            } catch (RuntimeException source) {
                throw failure(Code.READ_FAILED);
            }
        } catch (DataAccessException storage) {
            throw failure(Code.STORAGE_UNAVAILABLE);
        } finally {
            clear(plaintext);
            clear(dek);
        }
    }

    private JdbcClient.StatementSpec scoped(String sql, Scope s) {
        return jdbc.sql(sql).param("deposit", s.depositId()).param("connection", s.connectionId())
                .param("owner", s.ownerId()).param("account", s.accountId())
                .param("environment", s.environment().name()).param("generation", s.generation());
    }

    private Row find(Scope scope) {
        return scoped("SELECT revision,format,key_version,wrapped_dek,nonce,ciphertext FROM broker_sync.credential_envelope WHERE "
                + SCOPED, scope).query((r, n) -> new Row(r.getLong(1), r.getInt(2), r.getString(3), r.getBytes(4),
                        r.getBytes(5), r.getBytes(6))).optional().orElse(null);
    }

    private Row load(Scope scope) {
        Row row = find(scope);
        if (row == null) throw failure(Code.DENIED);
        if (row.format() != FORMAT) throw failure(Code.INVALID_ENVELOPE);
        return row;
    }

    private void require(Action action, Scope scope, UUID runId, String externalAccountId) {
        Objects.requireNonNull(scope);
        final boolean allowed;
        try {
            allowed = authority.permits(action, scope, runId, externalAccountId);
        } catch (Exception notVerified) {
            throw failure(Code.AUTHORITY_UNAVAILABLE);
        }
        if (!allowed) throw failure(Code.DENIED);
    }

    private String activeVersion(Environment environment) {
        try {
            String version = keys.activeVersion(environment);
            if (version != null && version.matches("[A-Za-z0-9._-]{1,128}")) return version;
        } catch (Exception unavailable) {
            throw failure(Code.KEY_UNAVAILABLE);
        }
        throw failure(Code.KEY_UNAVAILABLE);
    }

    private byte[] wrap(Environment environment, String version, byte[] dek) {
        try {
            byte[] result = keys.wrap(environment, version, dek);
            if (result != null && result.length > 0) return result;
        } catch (Exception unavailable) {
            throw failure(Code.KEY_UNAVAILABLE);
        }
        throw failure(Code.KEY_UNAVAILABLE);
    }

    private byte[] unwrap(Environment environment, Row row) {
        try {
            byte[] result = keys.unwrap(environment, row.keyVersion(), row.wrappedDek());
            if (result != null && result.length == 32) return result;
            clear(result);
        } catch (Exception unavailable) {
            throw failure(Code.KEY_UNAVAILABLE);
        }
        throw failure(Code.KEY_UNAVAILABLE);
    }

    private static byte[] crypt(int mode, Scope s, byte[] dek, byte[] nonce, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(128, nonce));
            var context = String.join("|", "t-invest-credential", Integer.toString(FORMAT), s.depositId().toString(),
                    s.connectionId().toString(), Long.toString(s.ownerId()), s.accountId().toString(),
                    s.environment().name(), Long.toString(s.generation()));
            cipher.updateAAD(context.getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(data);
        } catch (AEADBadTagException swappedOrCorrupt) {
            throw failure(Code.INVALID_ENVELOPE);
        } catch (GeneralSecurityException unavailable) {
            throw failure(Code.CRYPTO_UNAVAILABLE);
        }
    }

    private static void clear(byte[] value) {
        if (value != null) Arrays.fill(value, (byte) 0);
    }

    public record Scope(UUID depositId, UUID connectionId, long ownerId, UUID accountId,
                        Environment environment, long generation) {
        public Scope {
            Objects.requireNonNull(depositId);
            Objects.requireNonNull(connectionId);
            Objects.requireNonNull(accountId);
            Objects.requireNonNull(environment);
            if (ownerId <= 0 || generation <= 0) throw failure(Code.INVALID_INPUT);
        }
        @Override public String toString() { return "BrokerCredentialScope"; }
    }

    public enum Environment { PRODUCTION, SANDBOX }
    public enum Action { DEPOSIT, ROTATE, DISCOVER, PROBE, READ, IMPORT, PORTFOLIO }
    public enum DepositResult { STORED, ALREADY_STORED }
    public enum RotationResult { ROTATED, STALE, ALREADY_CURRENT }
    public enum Code { DENIED, INVALID_INPUT, INVALID_ENVELOPE, KEY_UNAVAILABLE, AUTHORITY_UNAVAILABLE,
                       STORAGE_UNAVAILABLE, CRYPTO_UNAVAILABLE, READ_FAILED }

    /** Never resolve permissions from the envelope DB or reuse a cached positive decision. */
    public interface Authority {
        boolean permits(Action action, Scope scope, UUID requestId, String externalAccountId) throws Exception;
    }

    /** A key-service adapter is given a DEK, not its token, and must never export a KEK. */
    public interface WrappingKeys {
        String activeVersion(Environment environment) throws Exception;
        byte[] wrap(Environment environment, String version, byte[] dek) throws Exception;
        byte[] unwrap(Environment environment, String version, byte[] wrappedDek) throws Exception;
    }

    public static final class VaultFailure extends RuntimeException {
        private final Code code;
        private VaultFailure(Code code) { super("Broker credential operation failed: " + code); this.code = code; }
        public Code code() { return code; }
    }

    private static VaultFailure failure(Code code) { return new VaultFailure(code); }
    private record Row(long revision, int format, String keyVersion, byte[] wrappedDek, byte[] nonce, byte[] ciphertext) {}
}
