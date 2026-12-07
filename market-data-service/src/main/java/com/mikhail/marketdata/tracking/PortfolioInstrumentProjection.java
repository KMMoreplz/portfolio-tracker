package com.mikhail.marketdata.tracking;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Validates one portfolio reconciliation attempt before publishing its aggregate to readers. */
final class PortfolioInstrumentProjection {
    enum Status { FRESH, STALE, UNAVAILABLE }

    record Page(int schemaVersion, String namespace, UUID epoch, UUID snapshotId, long throughSeq,
                Instant confirmedAsOf, int pageIndex, List<String> ids, int totalCount, String setDigest,
                boolean complete, long unboundCount) {
        Page(int schemaVersion, String namespace, UUID epoch, UUID snapshotId, long throughSeq,
             Instant confirmedAsOf, int pageIndex, List<String> ids, int totalCount, String setDigest, boolean complete) {
            this(schemaVersion, namespace, epoch, snapshotId, throughSeq, confirmedAsOf, pageIndex, ids, totalCount, setDigest, complete, 0);
        }
        Page {
            if (ids != null) ids = Collections.unmodifiableList(new ArrayList<>(ids));
        }
    }

    record Snapshot(UUID snapshotId, long throughSeq, Instant confirmedAsOf, List<String> ids, Long unboundCount) {
        Snapshot {
            ids = List.copyOf(ids);
        }
    }

    record View(Status status, Optional<Snapshot> lastComplete) {}

    private record EncodedId(String id, byte[] utf8) {}

    private final int schemaVersion;
    private final String namespace;
    private final UUID epoch;
    private final Duration maxAge;
    private final Supplier<Optional<Snapshot>> load;
    private final Predicate<Snapshot> save;
    private volatile Snapshot lastComplete;

    PortfolioInstrumentProjection(int schemaVersion, String namespace, UUID epoch, Duration maxAge) {
        this(schemaVersion, namespace, epoch, maxAge, null, null);
    }

    PortfolioInstrumentProjection(int schemaVersion, String namespace, UUID epoch, Duration maxAge,
                                  Supplier<Optional<Snapshot>> load, Predicate<Snapshot> save) {
        this.schemaVersion = schemaVersion;
        this.namespace = Objects.requireNonNull(namespace);
        this.epoch = Objects.requireNonNull(epoch);
        this.maxAge = Objects.requireNonNull(maxAge);
        this.load = load;
        this.save = save;
        if (schemaVersion < 1 || namespace.isBlank() || maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("Invalid snapshot compatibility policy");
        }
    }

    /** Missing, invalid or obsolete attempts leave the last complete snapshot untouched. */
    synchronized boolean publish(List<Page> pages, Instant now) {
        Objects.requireNonNull(now);
        if (pages == null || pages.isEmpty()) return false;

        var first = pages.getFirst();
        if (first == null || first.schemaVersion() != schemaVersion || !namespace.equals(first.namespace())
                || !epoch.equals(first.epoch()) || first.snapshotId() == null || first.throughSeq() < 0
                || first.totalCount() < 0 || first.unboundCount() < 0 || !freshAt(first.confirmedAsOf(), now)) {
            return false;
        }
        var previous = storedSnapshot();
        if (previous != null && (first.throughSeq() < previous.throughSeq()
                || first.confirmedAsOf().isBefore(previous.confirmedAsOf()))) {
            return false;
        }

        var unique = new HashSet<String>();
        var encoded = new ArrayList<EncodedId>();
        var encoder = StandardCharsets.UTF_8.newEncoder();
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            if (page == null || !sameEnvelope(first, page) || page.pageIndex() != i
                    || page.complete() != (i == pages.size() - 1) || page.ids() == null) {
                return false;
            }
            for (String id : page.ids()) {
                if (id == null || id.isBlank() || !encoder.canEncode(id) || !unique.add(id)
                        || unique.size() > first.totalCount()) {
                    return false;
                }
                encoded.add(new EncodedId(id, id.getBytes(StandardCharsets.UTF_8)));
            }
        }
        if (encoded.size() != first.totalCount()) return false;
        encoded.sort((left, right) -> Arrays.compareUnsigned(left.utf8(), right.utf8()));
        if (!setDigest(encoded).equals(first.setDigest())) return false;

        var candidate = new Snapshot(first.snapshotId(), first.throughSeq(), first.confirmedAsOf(),
                encoded.stream().map(EncodedId::id).toList(), first.unboundCount());
        if (previous != null) {
            if (previous.snapshotId().equals(candidate.snapshotId())) return previous.equals(candidate);
            if (previous.throughSeq() == candidate.throughSeq() && !previous.ids().equals(candidate.ids())) {
                return false;
            }
        }
        if (save != null) return save.test(candidate);
        lastComplete = candidate;
        return true;
    }

    View view(Instant now) {
        Objects.requireNonNull(now);
        var current = storedSnapshot();
        if (current == null) return new View(Status.UNAVAILABLE, Optional.empty());
        return new View(freshAt(current.confirmedAsOf(), now) ? Status.FRESH : Status.STALE, Optional.of(current));
    }

    private Snapshot storedSnapshot() {
        return load == null ? lastComplete : load.get().orElse(null);
    }

    private boolean freshAt(Instant confirmedAsOf, Instant now) {
        return confirmedAsOf != null && !confirmedAsOf.isAfter(now)
                && Duration.between(confirmedAsOf, now).compareTo(maxAge) <= 0;
    }

    private static boolean sameEnvelope(Page left, Page right) {
        return left.schemaVersion() == right.schemaVersion() && left.namespace().equals(right.namespace())
                && left.epoch().equals(right.epoch()) && left.snapshotId().equals(right.snapshotId())
                && left.throughSeq() == right.throughSeq() && left.confirmedAsOf().equals(right.confirmedAsOf())
                && left.totalCount() == right.totalCount() && left.unboundCount() == right.unboundCount()
                && Objects.equals(left.setDigest(), right.setDigest());
    }

    /** Hashes sorted UTF-8 bytes with an unsigned four-byte big-endian length before each ID. */
    private static String setDigest(List<EncodedId> sortedIds) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var id : sortedIds) {
                int length = id.utf8().length;
                digest.update((byte) (length >>> 24));
                digest.update((byte) (length >>> 16));
                digest.update((byte) (length >>> 8));
                digest.update((byte) length);
                digest.update(id.utf8());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JVM", impossible);
        }
    }
}
