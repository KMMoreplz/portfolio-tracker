package com.mikhail.marketdata.tracking;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.mikhail.marketdata.tracking.PortfolioInstrumentProjection.Status.FRESH;
import static com.mikhail.marketdata.tracking.PortfolioInstrumentProjection.Status.STALE;
import static com.mikhail.marketdata.tracking.PortfolioInstrumentProjection.Status.UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

class PortfolioInstrumentProjectionTest {
    private static final String NAMESPACE = "test-instrument-catalog";
    private static final UUID EPOCH = new UUID(0, 1);
    private static final UUID FIRST = new UUID(0, 2);
    private static final UUID SECOND = new UUID(0, 3);
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final Duration MAX_AGE = Duration.ofMinutes(5);
    // Independent SHA-256 vectors for length-prefixed UTF-8 IDs sorted by unsigned encoded bytes.
    private static final String EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String A = "4f2f02233fa190d3fdbb39b9435bd59ff90aafaf5c8c27a9a9d27076eb309eba";
    private static final String AB = "fa9632bd7166810541d92d302c89b6e21dac749820dd8c34496887050b587221";
    private final PortfolioInstrumentProjection projection = new PortfolioInstrumentProjection(1, NAMESPACE, EPOCH, MAX_AGE);

    @Test
    void publishesOnlyTheWholeVerifiedSetInCanonicalOrder() {
        var first = page(FIRST, 7, NOW, 0, List.of("id-B"), 2, AB, false);
        var terminal = page(FIRST, 7, NOW, 1, List.of("id-A"), 2, AB, true);

        assertFalse(projection.publish(List.of(first), NOW));
        assertEquals(UNAVAILABLE, projection.view(NOW).status());
        assertTrue(projection.view(NOW).lastComplete().isEmpty());
        assertTrue(projection.publish(List.of(first, terminal), NOW));
        var view = projection.view(NOW);
        assertEquals(FRESH, view.status());
        var snapshot = view.lastComplete().orElseThrow();
        assertEquals(7, snapshot.throughSeq());
        assertEquals(List.of("id-A", "id-B"), snapshot.ids());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.ids().clear());
    }

    @Test
    void incompleteOrCorruptedEmptyResponseCannotEraseButConfirmedEmptyCan() {
        seed();
        Instant next = NOW.plusSeconds(1);
        assertRejected(List.of(), next);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of(), 0, EMPTY, false)), next);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of(), 1, EMPTY, true)), next);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of(), 0, A, true)), next);

        assertTrue(projection.publish(List.of(page(SECOND, 8, next, 0, List.of(), 0, EMPTY, true)), next));
        assertEquals(FRESH, projection.view(next).status());
        assertTrue(projection.view(next).lastComplete().orElseThrow().ids().isEmpty());
    }

    @Test
    void rejectsPageGapsMixedSnapshotsAndDuplicateIdsWithoutReplacingTheSet() {
        seed();
        Instant next = NOW.plusSeconds(1);
        var first = page(SECOND, 8, next, 0, List.of("id-B"), 2, AB, false);
        assertRejected(List.of(first, page(SECOND, 8, next, 2, List.of("id-A"), 2, AB, true)), next);
        assertRejected(List.of(first, page(FIRST, 8, next, 1, List.of("id-A"), 2, AB, true)), next);
        assertRejected(List.of(first, page(SECOND, 9, next, 1, List.of("id-A"), 2, AB, true)), next);
        assertRejected(List.of(first, page(SECOND, 8, next, 1, List.of("id-B"), 2, AB, true)), next);
        assertRejected(List.of(first, page(SECOND, 8, NOW, 1, List.of("id-A"), 2, AB, true)), next);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of("id-B"), 2, AB, true),
                page(SECOND, 8, next, 1, List.of("id-A"), 2, AB, true)), next);
    }

    @Test
    void rejectsUnknownSchemaNamespaceAndEpoch() {
        seed();
        Instant next = NOW.plusSeconds(1);
        assertRejected(List.of(new PortfolioInstrumentProjection.Page(2, NAMESPACE, EPOCH, SECOND,
                8, next, 0, List.of(), 0, EMPTY, true)), next);
        assertRejected(List.of(new PortfolioInstrumentProjection.Page(1, "other", EPOCH, SECOND,
                8, next, 0, List.of(), 0, EMPTY, true)), next);
        assertRejected(List.of(new PortfolioInstrumentProjection.Page(1, NAMESPACE, new UUID(0, 9), SECOND,
                8, next, 0, List.of(), 0, EMPTY, true)), next);
    }

    @Test
    void retainedSetBecomesStaleByProducerTimeNotDeliveryTime() {
        seed();
        Instant deadline = NOW.plus(MAX_AGE);
        assertEquals(FRESH, projection.view(deadline).status());
        Instant late = deadline.plusNanos(1);
        assertRejected(List.of(page(SECOND, 8, NOW, 0, List.of(), 0, EMPTY, true)), late);
        assertRejected(List.of(page(SECOND, 8, late.plusNanos(1), 0, List.of(), 0, EMPTY, true)), late);
        assertEquals(STALE, projection.view(late).status());
        assertEquals(NOW, projection.view(late).lastComplete().orElseThrow().confirmedAsOf());
    }

    @Test
    void permitsFreshProofOfUnchangedSetButRejectsRollbackAndWatermarkConflict() {
        seed();
        assertTrue(projection.publish(List.of(page(FIRST, 7, NOW, 0, List.of("id-A"), 1, A, true)), NOW));
        Instant next = NOW.plusSeconds(1);
        assertRejected(List.of(page(SECOND, 6, next, 0, List.of(), 0, EMPTY, true)), next);
        assertRejected(List.of(page(SECOND, 7, next, 0, List.of(), 0, EMPTY, true)), next);
        assertRejected(List.of(page(FIRST, 8, next, 0, List.of(), 0, EMPTY, true)), next);
        assertRejected(List.of(page(SECOND, 8, NOW.minusNanos(1), 0, List.of(), 0, EMPTY, true)), next);

        assertTrue(projection.publish(List.of(page(SECOND, 7, next, 0, List.of("id-A"), 1, A, true)), next));
        assertEquals(next, projection.view(next).lastComplete().orElseThrow().confirmedAsOf());
        assertEquals(SECOND, projection.view(next).lastComplete().orElseThrow().snapshotId());
    }

    @Test
    void copiesPageIdsAndRejectsInvalidIds() {
        var ids = new ArrayList<>(List.of("id-A"));
        var page = page(FIRST, 7, NOW, 0, ids, 1, A, true);
        ids.clear();
        assertTrue(projection.publish(List.of(page), NOW));
        Instant next = NOW.plusSeconds(1);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of(" "), 1, A, true)), next);
        assertRejected(List.of(page(SECOND, 8, next, 0, List.of("\uD800"), 1, A, true)), next);
    }

    private void seed() {
        assertTrue(projection.publish(List.of(page(FIRST, 7, NOW, 0, List.of("id-A"), 1, A, true)), NOW),
                "the verified baseline set must be published before testing rejection");
    }

    private void assertRejected(List<PortfolioInstrumentProjection.Page> pages, Instant at) {
        var before = projection.view(at);
        assertFalse(projection.publish(pages, at));
        assertEquals(before, projection.view(at));
    }

    private static PortfolioInstrumentProjection.Page page(UUID id, long seq, Instant confirmed, int index,
                                                           List<String> ids, int count, String digest, boolean complete) {
        return new PortfolioInstrumentProjection.Page(1, NAMESPACE, EPOCH, id, seq, confirmed, index,
                ids, count, digest, complete);
    }
}
