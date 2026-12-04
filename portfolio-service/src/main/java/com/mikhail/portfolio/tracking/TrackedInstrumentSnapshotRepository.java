package com.mikhail.portfolio.tracking;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Repository
class TrackedInstrumentSnapshotRepository {
    record Version(UUID epoch, long throughSeq, String setDigest, Instant lastConfirmedAt) {}
    record Evidence(List<String> ids, long unresolved, Instant confirmedAt) {}

    private final JdbcClient jdbc;

    TrackedInstrumentSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Version lockVersion() {
        return jdbc.sql("""
                SELECT epoch, through_seq, set_digest, last_confirmed_at
                FROM legacy_tracked_snapshot_version WHERE singleton FOR UPDATE
                """).query((rs, row) -> {
            var confirmed = rs.getObject("last_confirmed_at", OffsetDateTime.class);
            return new Version(rs.getObject("epoch", UUID.class), rs.getLong("through_seq"),
                    rs.getString("set_digest"), confirmed == null ? null : confirmed.toInstant());
        }).single();
    }

    Evidence observeLegacyMembership() {
        // This is the current local position/catalog namespace, not a mapping to any exchange symbol.
        return jdbc.sql("""
                SELECT COALESCE(array_agg(DISTINCT s.id) FILTER (WHERE s.id IS NOT NULL), ARRAY[]::BIGINT[]) AS ids,
                       count(*) FILTER (WHERE s.id IS NULL) AS unresolved,
                       statement_timestamp() AS confirmed_at
                FROM (SELECT DISTINCT ticker, currency FROM position) p
                LEFT JOIN securities s ON s.ticker = p.ticker AND s.currency = p.currency
                """).query((rs, row) -> {
            var ids = rs.getArray("ids");
            try {
                return new Evidence(Arrays.stream((Long[]) ids.getArray()).map(Object::toString).sorted().toList(),
                        rs.getLong("unresolved"), rs.getObject("confirmed_at", OffsetDateTime.class).toInstant());
            } finally {
                ids.free();
            }
        }).single();
    }

    void confirm(UUID epoch, long sequence, String digest, Instant confirmedAt) {
        if (jdbc.sql("""
                UPDATE legacy_tracked_snapshot_version
                SET epoch = :epoch, through_seq = :seq, set_digest = :digest, last_confirmed_at = :confirmed
                WHERE singleton
                """).param("epoch", epoch).param("seq", sequence).param("digest", digest)
                .param("confirmed", confirmedAt.atOffset(ZoneOffset.UTC)).update() != 1) {
            throw new IllegalStateException("Missing tracked snapshot version row");
        }
    }
}
