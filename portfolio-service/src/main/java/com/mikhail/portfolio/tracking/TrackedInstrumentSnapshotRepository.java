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
    record Evidence(List<String> ids, long unresolved, long unbound, Instant confirmedAt) {}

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
                SELECT COALESCE(array_agg(DISTINCT key) FILTER (WHERE key IS NOT NULL), ARRAY[]::TEXT[]) AS ids,
                       count(*) FILTER (WHERE key IS NULL AND NOT declared) AS unresolved,
                       count(*) FILTER (WHERE key IS NULL AND declared) AS unbound,
                       statement_timestamp() AS confirmed_at
                FROM (SELECT p.market_membership_declared AS declared, l.id::text || '@' ||
                        encode(sha256(convert_to(jsonb_build_array(l.ticker,venue,source_name,external_id,issue_isin,trading_class,instrument_kind,l.currency)::text,'UTF8')),'hex') AS key
                      FROM position p LEFT JOIN position_market_listing l ON l.id=p.market_listing_id
                        AND l.currency=p.currency AND l.ticker=p.ticker) memberships
                """).query((rs, row) -> {
            var ids = rs.getArray("ids");
            try {
                return new Evidence(Arrays.stream((String[]) ids.getArray()).sorted().toList(),
                        rs.getLong("unresolved"), rs.getLong("unbound"), rs.getObject("confirmed_at", OffsetDateTime.class).toInstant());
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
