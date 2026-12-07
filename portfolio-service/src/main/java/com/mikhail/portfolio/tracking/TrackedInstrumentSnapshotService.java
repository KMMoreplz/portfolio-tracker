package com.mikhail.portfolio.tracking;

import com.mikhail.common.events.TrackedInstrumentsChangedV1;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
class TrackedInstrumentSnapshotService {
    static final String NAMESPACE = "portfolio-verified-listings-v2";

    public record Snapshot(int schemaVersion, String namespace, UUID epoch, UUID snapshotId, long throughSeq,
                           Instant confirmedAsOf, int pageIndex, List<String> ids, int totalCount, String setDigest,
                           boolean complete, long unboundCount) {}

    private final TrackedInstrumentSnapshotRepository repository;
    private final TrackedSnapshotOutboxRepository outbox;

    TrackedInstrumentSnapshotService(TrackedInstrumentSnapshotRepository repository,
                                     TrackedSnapshotOutboxRepository outbox) {
        this.repository = repository;
        this.outbox = outbox;
    }

    static final class LegacyBindingRequired extends RuntimeException {
        final long count;
        LegacyBindingRequired(long count) { this.count = count; }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Snapshot> reconcile(UUID epoch) {
        return reconcile(epoch, true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void publishChangedRevision(UUID epoch) {
        reconcile(epoch, false);
    }

    private Optional<Snapshot> reconcile(UUID epoch, boolean refreshUnchanged) {
        // Acquire the serialization lock before the read statement, so a waiter cannot publish its old DB snapshot.
        var previous = repository.lockVersion();
        if (previous.epoch() != null && !previous.epoch().equals(epoch)) return Optional.empty();
        var observed = repository.observeLegacyMembership();
        if (observed.unresolved() != 0) throw new LegacyBindingRequired(observed.unresolved());
        if (previous.lastConfirmedAt() != null && observed.confirmedAt().isBefore(previous.lastConfirmedAt())) {
            return Optional.empty();
        }
        var digest = digest(observed.ids());
        boolean membershipChanged = !digest.equals(previous.setDigest());
        if (!membershipChanged && !refreshUnchanged) return Optional.empty();
        long sequence = membershipChanged ? Math.incrementExact(previous.throughSeq()) : previous.throughSeq();
        var snapshotId = UUID.randomUUID();
        repository.confirm(epoch, sequence, digest, observed.confirmedAt());
        if (membershipChanged) {
            var mode = previous.throughSeq() == 0 ? "bootstrap" : "live";
            outbox.append(new TrackedInstrumentsChangedV1(TrackedInstrumentsChangedV1.SCHEMA_VERSION,
                    UUID.randomUUID(), NAMESPACE, epoch, sequence, snapshotId, mode, observed.confirmedAt(), digest));
        }
        return Optional.of(new Snapshot(2, NAMESPACE, epoch, snapshotId, sequence, observed.confirmedAt(),
                0, observed.ids(), observed.ids().size(), digest, true, observed.unbound()));
    }

    // Local database IDs are decimal ASCII; lexical string ordering is the UTF-8 byte order for this namespace.
    private static String digest(List<String> ids) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            var length = ByteBuffer.allocate(Integer.BYTES);
            for (var id : ids) {
                var bytes = id.getBytes(StandardCharsets.UTF_8);
                hash.update(length.putInt(0, bytes.length).array());
                hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JVM", impossible);
        }
    }
}
