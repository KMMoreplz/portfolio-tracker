package com.mikhail.events;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Optional;
import java.util.UUID;

/** An instance is bound to the owning service's DataSource and local relation. */
public final class Outbox {
    public record Event(UUID id, String topic, String key, long sequence, String payload) {}
    record Pending(Event event, int attempts) {}
    public record Backlog(long pending,long parked,long oldestPendingSeconds) {}
    private final JdbcClient jdbc;
    private final String table;
    private final boolean suppressible;

    public Outbox(JdbcClient jdbc, String table) {
        this(jdbc,table,false);
    }

    /** Opt-in only on a relation with the suppressible-outbox migration. */
    public static Outbox suppressible(JdbcClient jdbc, String table) { return new Outbox(jdbc,table,true); }

    private Outbox(JdbcClient jdbc, String table, boolean suppressible) {
        if (!table.matches("[a-z_]+(?:\\.[a-z_]+)?")) throw new IllegalArgumentException("Invalid outbox relation");
        this.jdbc = jdbc;
        this.table = table;
        this.suppressible=suppressible;
    }

    public void append(Event event) {
        int inserted = jdbc.sql("INSERT INTO " + table + """
                 (event_id,topic,partition_key,aggregate_sequence,payload) VALUES (:id,:topic,:key,:seq,:body)
                """).param("id", event.id()).param("topic", event.topic()).param("key", event.key())
                .param("seq", event.sequence()).param("body", event.payload()).update();
        if (inserted != 1) throw new IllegalStateException("Outbox append did not persist one envelope");
    }

    public Backlog backlog() {
        return jdbc.sql("""
                SELECT count(*) FILTER (WHERE dead_at IS NULL),count(*) FILTER (WHERE dead_at IS NOT NULL),
                       COALESCE(EXTRACT(EPOCH FROM (statement_timestamp()-min(created_at))),0)::bigint
                  FROM %s WHERE published_at IS NULL %s
                """.formatted(table,suppressible ? "AND suppressed_at IS NULL" : "")).query((r,i) -> new Backlog(r.getLong(1),r.getLong(2),r.getLong(3))).single();
    }

    Optional<Pending> lockNext() {
        return jdbc.sql("""
                SELECT o.event_id,o.topic,o.partition_key,o.aggregate_sequence,o.payload,o.attempts
                  FROM %1$s o
                 WHERE o.published_at IS NULL AND o.dead_at IS NULL AND o.next_attempt_at <= statement_timestamp() %2$s
                   AND NOT EXISTS (SELECT FROM %1$s earlier WHERE earlier.topic=o.topic
                     AND earlier.partition_key=o.partition_key AND earlier.aggregate_sequence<o.aggregate_sequence
                     AND earlier.published_at IS NULL %3$s)
                 ORDER BY o.next_attempt_at,o.created_at,o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED
                """.formatted(table,suppressible ? "AND o.suppressed_at IS NULL" : "",
                suppressible ? "AND earlier.suppressed_at IS NULL" : "")).query((r,i) -> new Pending(new Event(r.getObject(1,UUID.class),
                r.getString(2),r.getString(3),r.getLong(4),r.getString(5)),r.getInt(6))).optional();
    }

    void published(UUID id) {
        jdbc.sql("UPDATE " + table + " SET published_at=statement_timestamp() WHERE event_id=:id").param("id",id).update();
    }

    void suppress(UUID id) {
        if (!suppressible) throw new IllegalStateException("Outbox is not suppressible");
        jdbc.sql("UPDATE " + table + " SET suppressed_at=statement_timestamp() WHERE event_id=:id")
                .param("id",id).update();
    }

    void defer(UUID id) {
        jdbc.sql("UPDATE " + table + " SET next_attempt_at=statement_timestamp()+interval '1 second' WHERE event_id=:id")
                .param("id",id).update();
    }

    void failed(Pending pending, int maxAttempts) {
        int attempts = pending.attempts() + 1;
        jdbc.sql("UPDATE " + table + """
                 SET attempts=:attempts, next_attempt_at=statement_timestamp() + (:seconds * interval '1 second'),
                     dead_at=CASE WHEN :dead THEN statement_timestamp() ELSE NULL END WHERE event_id=:id
                """).param("attempts",attempts).param("seconds",1L << Math.min(attempts,8))
                .param("dead",attempts >= maxAttempts).param("id",pending.event().id()).update();
    }
}
