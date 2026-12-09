package com.mikhail.brokersync;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class ImportDeliveryProgress {
    private final JdbcClient jdbc;

    public ImportDeliveryProgress(JdbcClient jdbc) { this.jdbc=jdbc; }

    public record Progress(int stagedPages,long envelopes,long published,long received,long applied,long pendingAdjudication,
                           long parked,long suppressed,boolean superseded,boolean conflict,boolean sealed) {}

    public Optional<Progress> load(UUID run) {
        return jdbc.sql("""
                SELECT r.checkpoint,count(o.event_id),count(o.published_at),count(a.source_event_id),
                       count(*) FILTER(WHERE a.outcome='applied'),count(*) FILTER(WHERE a.outcome='partial'),count(o.dead_at) FILTER(WHERE o.suppressed_at IS NULL),count(o.suppressed_at),a0.generation<>r.generation,
                       r.conflict,r.terminal_digest IS NOT NULL
                FROM broker_sync.import_run r JOIN broker_sync.import_account a0 ON a0.account_id=r.account_id
                LEFT JOIN broker_sync.outbox o ON o.partition_key=r.account_id::text
                  AND o.aggregate_sequence / 4294967296 = r.generation
                LEFT JOIN broker_sync.import_ack a ON a.source_event_id=o.event_id
                WHERE r.run_id=:run GROUP BY r.run_id,a0.generation
                """).param("run",run).query((r,i) -> new Progress(r.getInt(1),r.getLong(2),r.getLong(3),r.getLong(4),
                        r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getBoolean(9),r.getBoolean(10),r.getBoolean(11))).optional();
    }
}
