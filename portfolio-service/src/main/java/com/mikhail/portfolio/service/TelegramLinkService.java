package com.mikhail.portfolio.service;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.error.InvalidLinkCodeException;
import com.mikhail.portfolio.model.User;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.annotation.Value;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class TelegramLinkService {
    static final Duration LINK_TTL = Duration.ofMinutes(15);
    private static final Duration GRANT_TTL = Duration.ofDays(30);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final SecretKey fingerprintKey;
    private final TelegramRateLimiter rateLimiter;
    private final UserRepository users;

    /**
     * Derives the HMAC key from UTF-8 bytes of the configured secret.
     * In {@code prod}, {@code DeploymentSettings} requires a 32-byte unpadded base64url secret (256-bit entropy);
     * UTF-8 encoding is preserved for compatibility with existing DB fingerprints and dev/test string defaults.
     */
    public TelegramLinkService(JdbcClient jdbc,
                               @Value("${app.security.telegram-fingerprint-key}") String fingerprintKey,
                               TelegramRateLimiter rateLimiter, UserRepository users) {
        this.jdbc = jdbc;
        this.fingerprintKey = new SecretKeySpec(fingerprintKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.rateLimiter = rateLimiter;
        this.users = users;
    }

    @Transactional
    public IssuedCode issue(long ownerId) {
        jdbc.sql("SELECT id FROM users WHERE id = :owner FOR UPDATE")
                .param("owner", ownerId).query(Long.class).single();
        Optional<String> previous = jdbc.sql("""
                DELETE FROM telegram_link_intent WHERE user_id = :owner RETURNING code_fingerprint
                """).param("owner", ownerId).query(String.class).optional();
        for (int i = 0; i < 16; i++) {
            String code = sixDigits(RANDOM.nextInt(1_000_000));
            String codeHash = fingerprint("start", code);
            if (previous.filter(codeHash::equals).isPresent()) continue;
            OffsetDateTime expiresAt = OffsetDateTime.now().plus(LINK_TTL);
            int inserted = jdbc.sql("""
                    INSERT INTO telegram_link_intent (user_id, code_fingerprint, expires_at)
                    VALUES (:owner, :code, :expiresAt) ON CONFLICT DO NOTHING
                    """).param("owner", ownerId).param("code", codeHash)
                    .param("expiresAt", expiresAt).update();
            if (inserted == 1) return new IssuedCode(code, expiresAt);
        }
        throw new IllegalStateException("Не удалось выдать новый код привязки");
    }

    @Transactional
    public PendingLink propose(String code, long chatId, String proof) {
        String codeHash = fingerprint("start", code);
        String proofHash = proofFor(chatId, proof);
        String challenge = confirmationCode(proofHash);
        Optional<OffsetDateTime> previous = findSamePending(codeHash, chatId, proofHash);
        if (previous.isPresent()) return new PendingLink(challenge, previous.get());
        rateLimiter.proposal(chatId);
        OffsetDateTime expiresAt = jdbc.sql("""
                UPDATE telegram_link_intent
                SET chat_id = :chat, proof_fingerprint = :proof, confirmation_fingerprint = :confirmation
                WHERE code_fingerprint = :code AND expires_at > clock_timestamp() AND chat_id IS NULL
                RETURNING expires_at
                """).param("chat", chatId).param("proof", proofHash)
                .param("confirmation", fingerprint("confirmation", proofHash + ":" + challenge))
                .param("code", codeHash).query(OffsetDateTime.class).optional()
                .orElseGet(() -> findSamePending(codeHash, chatId, proofHash)
                        .orElseThrow(InvalidLinkCodeException::new));
        return new PendingLink(challenge, expiresAt);
    }

    private Optional<OffsetDateTime> findSamePending(String codeHash, long chatId, String proofHash) {
        return jdbc.sql("""
                SELECT expires_at FROM telegram_link_intent WHERE code_fingerprint = :code
                AND chat_id = :chat AND proof_fingerprint = :proof AND expires_at > clock_timestamp()
                """).param("chat", chatId).param("proof", proofHash).param("code", codeHash)
                .query(OffsetDateTime.class).optional();
    }

    @Transactional
    public void confirm(long ownerId, String challenge) {
        rateLimiter.confirmation(ownerId);
        jdbc.sql("SELECT id FROM users WHERE id = :owner FOR UPDATE")
                .param("owner", ownerId).query(Long.class).single();
        Proposal proposal = jdbc.sql("""
                SELECT chat_id, proof_fingerprint FROM telegram_link_intent
                WHERE user_id = :owner AND chat_id IS NOT NULL AND expires_at > clock_timestamp()
                FOR UPDATE
                """).param("owner", ownerId).query((rs, n) ->
                new Proposal(rs.getLong(1), rs.getString(2))).optional().orElseThrow(InvalidLinkCodeException::new);
        if (jdbc.sql("""
                DELETE FROM telegram_link_intent WHERE user_id = :owner
                AND confirmation_fingerprint = :challenge AND expires_at > clock_timestamp()
                """).param("owner", ownerId).param("challenge", fingerprint("confirmation", proposal.proof() + ":" + challenge))
                .update() != 1) throw new InvalidLinkCodeException();
        // Release only an expired reservation; the UNIQUE chat_id constraint still arbitrates concurrent confirmations.
        jdbc.sql("DELETE FROM telegram_binding WHERE chat_id = :chat AND expires_at <= clock_timestamp()")
                .param("chat", proposal.chat()).update();
        UUID generation = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO telegram_binding (user_id, chat_id, proof_fingerprint, generation, grant_fingerprint, expires_at)
                    VALUES (:owner, :chat, :proof, :generation, :grant, :expiresAt)
                    ON CONFLICT (user_id) DO UPDATE SET chat_id = EXCLUDED.chat_id,
                        proof_fingerprint = EXCLUDED.proof_fingerprint, generation = EXCLUDED.generation,
                        grant_fingerprint = EXCLUDED.grant_fingerprint, expires_at = EXCLUDED.expires_at
                    """).param("owner", ownerId).param("chat", proposal.chat()).param("proof", proposal.proof())
                    .param("generation", generation).param("grant", fingerprint("active", grant(proposal.proof(), generation)))
                    .param("expiresAt", OffsetDateTime.now().plus(GRANT_TTL)).update();
        } catch (DuplicateKeyException ignored) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Чат уже привязан. Сначала отвяжите его в Telegram");
        }
    }

    @Transactional(readOnly = true)
    public Optional<ActiveLink> result(long chatId, String proof) {
        var state = findLink(chatId, proof).orElseThrow(InvalidCredentialsException::new);
        return state instanceof ActiveLink active ? Optional.of(active) : Optional.empty();
    }

    @Transactional(readOnly = true)
    public Optional<ResumeLink> resume(long chatId, String proof) {
        return findLink(chatId, proof);
    }

    private Optional<ResumeLink> findLink(long chatId, String proof) {
        String hash = proofFor(chatId, proof);
        // Check pending first: confirmation consumes the intent and installs the grant in one transaction.
        var expiresAt = jdbc.sql("""
                SELECT expires_at FROM telegram_link_intent
                WHERE chat_id = :chat AND proof_fingerprint = :proof AND expires_at > clock_timestamp()
                """).param("chat", chatId).param("proof", hash).query(OffsetDateTime.class).optional();
        if (expiresAt.isPresent()) return expiresAt.map(expiry -> new PendingLink(confirmationCode(hash), expiry));
        return jdbc.sql("""
                SELECT b.user_id, u.email, b.generation, b.expires_at
                FROM telegram_binding b JOIN users u ON u.id = b.user_id
                WHERE b.chat_id = :chat AND b.proof_fingerprint = :proof AND b.expires_at > clock_timestamp()
                """).param("chat", chatId).param("proof", hash).<ResumeLink>query((rs, n) -> new ActiveLink(
                rs.getLong(1), rs.getString(2), grant(hash, rs.getObject(3, UUID.class)),
                rs.getObject(4, OffsetDateTime.class))).optional();
    }

    @Transactional(readOnly = true)
    public User requireGrant(long chatId, String token) {
        long owner = jdbc.sql("""
                SELECT user_id FROM telegram_binding WHERE chat_id = :chat AND grant_fingerprint = :grant
                AND expires_at > clock_timestamp()
                """).param("chat", chatId).param("grant", fingerprint("active", token)).query(Long.class)
                .optional().orElseThrow(InvalidCredentialsException::new);
        return users.findById(owner).orElseThrow(InvalidCredentialsException::new);
    }

    public record BrokerSharing(UUID selection, UUID bindingVersion, boolean chatLinked, boolean enabled) {}

    @Transactional(readOnly = true)
    public BrokerSharing brokerSharing(long owner,UUID account,UUID selection) {
        return jdbc.sql("""
                SELECT b.generation,s.version IS NOT NULL AS enabled FROM telegram_binding b LEFT JOIN telegram_broker_share s
                  ON s.user_id=b.user_id AND s.binding_generation=b.generation AND s.account_id=:account AND s.deposit_id=:deposit
                WHERE b.user_id=:owner AND b.expires_at>clock_timestamp()
                """).param("account",account).param("deposit",selection).param("owner",owner).query((rs,n) ->
                new BrokerSharing(selection,rs.getObject("generation",UUID.class),true,rs.getBoolean("enabled")))
                .optional().orElse(new BrokerSharing(selection,null,false,false));
    }

    @Transactional
    public BrokerSharing changeBrokerSharing(long owner,UUID account,UUID selection,UUID expectedBinding,boolean enabled) {
        // Both intents must act on the binding the user saw, not whatever binding exists on arrival.
        var binding=jdbc.sql("""
                SELECT generation FROM telegram_binding WHERE user_id=:owner AND expires_at>clock_timestamp() FOR UPDATE
                """).param("owner",owner).query(UUID.class).optional().filter(version -> version.equals(expectedBinding))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,"Привязка Telegram изменилась"));
        if (!enabled) {
            jdbc.sql("""
                    DELETE FROM telegram_broker_share WHERE user_id=:owner AND account_id=:account AND deposit_id=:deposit
                      AND binding_generation=:binding
                    """).param("owner",owner).param("account",account).param("deposit",selection).param("binding",binding).update();
            return brokerSharing(owner,account,selection);
        }
        int changed=jdbc.sql("""
                INSERT INTO telegram_broker_share AS prior(account_id,user_id,binding_generation,deposit_id,version)
                SELECT id,owner_id,:binding,:deposit,:version FROM ledger_account
                WHERE id=:account AND owner_id=:owner AND mode='BROKER'
                ON CONFLICT(account_id) DO UPDATE SET binding_generation=EXCLUDED.binding_generation,
                  deposit_id=EXCLUDED.deposit_id,version=EXCLUDED.version WHERE prior.user_id=EXCLUDED.user_id
                """).param("account",account).param("owner",owner).param("binding",binding).param("deposit",selection)
                .param("version",UUID.randomUUID()).update();
        if (changed!=1) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return brokerSharing(owner,account,selection);
    }

    @Transactional(readOnly = true)
    public UUID brokerShareVersion(long owner,long chatId,String token,UUID account,UUID deposit) {
        return jdbc.sql("""
                SELECT s.version FROM telegram_broker_share s JOIN telegram_binding b
                  ON b.user_id=s.user_id AND b.generation=s.binding_generation
                JOIN ledger_account a ON a.id=s.account_id AND a.owner_id=b.user_id AND a.mode='BROKER'
                WHERE a.id=:account AND s.deposit_id=:deposit AND b.user_id=:owner AND b.chat_id=:chat
                  AND b.grant_fingerprint=:grant AND b.expires_at>clock_timestamp()
                """).param("account",account).param("deposit",deposit).param("owner",owner).param("chat",chatId)
                .param("grant",fingerprint("active",token)).query(UUID.class).optional().orElse(null);
    }

    @Transactional
    public void revoke(long chatId, String token) {
        jdbc.sql("""
                DELETE FROM telegram_binding WHERE chat_id = :chat AND grant_fingerprint = :grant
                """).param("chat", chatId).param("grant", fingerprint("active", token)).update();
    }

    @Transactional
    public void cancel(long chatId, String proof) {
        String hash = proofFor(chatId, proof);
        jdbc.sql("DELETE FROM telegram_link_intent WHERE chat_id = :chat AND proof_fingerprint = :proof")
                .param("chat", chatId).param("proof", hash).update();
        jdbc.sql("DELETE FROM telegram_binding WHERE chat_id = :chat AND proof_fingerprint = :proof")
                .param("chat", chatId).param("proof", hash).update();
    }

    private String grant(String proofHash, UUID generation) {
        return fingerprint("grant", proofHash + ":" + generation);
    }

    private record Proposal(long chat, String proof) {
    }

    public sealed interface ResumeLink permits PendingLink, ActiveLink {
    }

    public record ActiveLink(long userId, String email, String token, OffsetDateTime expiresAt) implements ResumeLink {
        @Override public String toString() { return "ActiveLink[redacted]"; }
    }

    private String proofFor(long chatId, String proof) {
        return fingerprint("proof", chatId + ":" + proof);
    }

    private String fingerprint(String purpose, String value) {
        return HexFormat.of().formatHex(mac(purpose, value));
    }

    private byte[] mac(String purpose, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(fingerprintKey);
            return mac.doFinal(("telegram-link-v1:" + purpose + ":" + value).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Не удалось вычислить отпечаток привязки", e);
        }
    }

    private String confirmationCode(String proofHash) {
        return sixDigits(Math.floorMod(ByteBuffer.wrap(mac("challenge", proofHash)).getInt(), 1_000_000));
    }

    private static String sixDigits(int number) {
        return String.format(Locale.ROOT, "%06d", number);
    }

    public record IssuedCode(String code, OffsetDateTime expiresAt) {
        @Override public String toString() { return "IssuedCode[redacted]"; }
    }

    public record PendingLink(String confirmationCode, OffsetDateTime expiresAt) implements ResumeLink {
        @Override public String toString() { return "PendingLink[redacted]"; }
    }
}
