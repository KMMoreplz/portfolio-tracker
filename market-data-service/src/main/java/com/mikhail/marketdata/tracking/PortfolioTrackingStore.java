package com.mikhail.marketdata.tracking;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class PortfolioTrackingStore {
    record Key(String namespace, UUID epoch, String mappingRevision) {}
    record Stored(PortfolioInstrumentProjection.Snapshot snapshot, List<String> tickers) {
        Stored { tickers = List.copyOf(tickers); }
    }

    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    PortfolioTrackingStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<Stored> load(Key key) {
        return jdbc.sql("""
                SELECT snapshot_id, through_seq, confirmed_at, ids, route_tickers
                  FROM market_data.portfolio_tracking_snapshot
                 WHERE namespace = :namespace AND epoch = :epoch AND mapping_revision = :revision
                """).param("namespace", key.namespace()).param("epoch", key.epoch()).param("revision", key.mappingRevision())
                .query((rs, row) -> new Stored(new PortfolioInstrumentProjection.Snapshot(rs.getObject("snapshot_id", UUID.class),
                        rs.getLong("through_seq"), rs.getObject("confirmed_at", OffsetDateTime.class).toInstant(),
                        json.readValue(rs.getString("ids"), STRINGS)), json.readValue(rs.getString("route_tickers"), STRINGS)))
                .optional();
    }

    boolean publish(Key key, PortfolioInstrumentProjection.Snapshot candidate) {
        // Resolve every ID and publish its envelope and ticker set in one statement. The upsert guard also
        // protects against another poller publishing a newer snapshot after this poller's initial read.
        return jdbc.sql("""
                WITH input AS (SELECT CAST(:ids AS jsonb) AS ids),
                resolved AS (
                    SELECT mapping.route_ticker
                      FROM input CROSS JOIN LATERAL jsonb_array_elements_text(input.ids) AS requested(id)
                      JOIN market_data.portfolio_tracking_mapping AS mapping
                        ON mapping.namespace = :namespace AND mapping.epoch = :epoch
                       AND mapping.mapping_revision = :revision AND mapping.instrument_id = requested.id
                ), resolved_set AS (
                    SELECT count(*) AS matched, COALESCE(jsonb_agg(route_ticker ORDER BY route_ticker), '[]'::jsonb) AS tickers
                    FROM resolved
                )
                INSERT INTO market_data.portfolio_tracking_snapshot AS prior
                    (namespace, epoch, mapping_revision, snapshot_id, through_seq, confirmed_at, ids, route_tickers)
                SELECT :namespace, :epoch, :revision, :snapshotId, :seq, :confirmedAt, input.ids, resolved_set.tickers
                FROM input CROSS JOIN resolved_set WHERE resolved_set.matched = jsonb_array_length(input.ids)
                ON CONFLICT (namespace, epoch, mapping_revision) DO UPDATE
                   SET snapshot_id = EXCLUDED.snapshot_id, through_seq = EXCLUDED.through_seq,
                       confirmed_at = EXCLUDED.confirmed_at, ids = EXCLUDED.ids, route_tickers = EXCLUDED.route_tickers
                 WHERE EXCLUDED.confirmed_at >= prior.confirmed_at AND EXCLUDED.through_seq >= prior.through_seq
                   AND (EXCLUDED.through_seq > prior.through_seq OR EXCLUDED.ids = prior.ids)
                   AND (EXCLUDED.snapshot_id <> prior.snapshot_id
                     OR (EXCLUDED.confirmed_at = prior.confirmed_at AND EXCLUDED.through_seq = prior.through_seq
                         AND EXCLUDED.ids = prior.ids AND EXCLUDED.route_tickers = prior.route_tickers))
                """).param("ids", json.writeValueAsString(candidate.ids())).param("namespace", key.namespace())
                .param("epoch", key.epoch()).param("revision", key.mappingRevision()).param("snapshotId", candidate.snapshotId())
                .param("seq", candidate.throughSeq()).param("confirmedAt", candidate.confirmedAsOf().atOffset(ZoneOffset.UTC))
                .update() == 1;
    }
}
