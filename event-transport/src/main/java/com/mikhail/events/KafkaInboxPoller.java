package com.mikhail.events;

import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.sql.SQLException;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import java.util.HashMap;
import java.util.HashSet;

/** A handler returns only after its local commit. The DLQ must ACK before a rejected offset advances. */
public final class KafkaInboxPoller implements AutoCloseable {
    public enum Disposition { APPLIED, REJECTED }
    @FunctionalInterface public interface Handler { Disposition record(ConsumerRecord<String,String> record); }
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(KafkaInboxPoller.class);
    private static final Set<String> INVALID_RECORD_STATES=Set.of("22001","22003","22007","22008","22P02");
    private static final int MAX_ATTEMPTS=5;
    private static final Duration DIAGNOSTIC_TIMEOUT=Duration.ofSeconds(1);
    private static final long DIAGNOSTIC_INTERVAL=Duration.ofMinutes(1).toNanos();
    public enum State { RUNNING, RETRYING, INTERVENTION_REQUIRED }
    public record PartitionStatus(State state,int attempts,Long blockedOffset,Long lag) {}
    private record Retry(long offset,int attempts,long retryAt) {
        boolean exhausted() { return attempts>=MAX_ATTEMPTS; }
    }
    private final Map<TopicPartition,Retry> retries=new HashMap<>();
    private final String group;
    private Long lastDiagnostic;
    private final ConsumerRebalanceListener rebalance=new ConsumerRebalanceListener() {
        @Override public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
            partitions.forEach(retries::remove);
        }
        @Override public void onPartitionsAssigned(Collection<TopicPartition> partitions) { }
    };
    private final KafkaConsumer<String,String> consumer;
    private final PollingRelay.Sender sender;
    private final Handler handler;

    public KafkaInboxPoller(KafkaConnection connection, String group, Collection<String> topics,
                            PollingRelay.Sender sender, Handler handler) {
        this.group=group;
        this.consumer=connection.consumer(group);
        this.consumer.subscribe(topics,rebalance); this.sender=sender; this.handler=handler;
    }

    public synchronized void once() {
        var batch=consumer.poll(Duration.ofMillis(200));
        retries.keySet().retainAll(consumer.assignment());
        var blocked=new HashSet<TopicPartition>();
        var committed=new HashMap<TopicPartition,OffsetAndMetadata>();
        RuntimeException failure=null;
        for (var entry:batch) {
            var partition=new TopicPartition(entry.topic(),entry.partition());
            if (blocked.contains(partition)) continue;
            try {
                var pending=retries.get(partition);
                if (pending!=null && pending.offset()==entry.offset() && (pending.exhausted() || System.nanoTime()-pending.retryAt()<0)) {
                    consumer.seek(partition,entry.offset());
                    blocked.add(partition);
                    continue;
                }
                handle(entry);
                retries.remove(partition);
                committed.put(partition,new OffsetAndMetadata(entry.offset()+1));
            } catch (PollingRelay.SendFailed | RuntimeException retry) {
                consumer.seek(partition,entry.offset());
                blocked.add(partition);
                var prior=retries.get(partition);
                int attempts=prior!=null && prior.offset()==entry.offset() ? prior.attempts()+1 : 1;
                long delayMs=100L << (attempts-1);
                var pending=new Retry(entry.offset(),attempts,System.nanoTime()+Duration.ofMillis(delayMs).toNanos());
                retries.put(partition,pending);
                if (pending.exhausted()) {
                    consumer.pause(Set.of(partition));
                    LOG.error("Kafka consumer intervention required: group={}, topic={}, partition={}, offset={}, attempts={}, error={}",
                            group,entry.topic(),entry.partition(),entry.offset(),attempts,retry.getClass().getSimpleName());
                } else {
                    LOG.warn("Kafka consumer retrying: group={}, topic={}, partition={}, offset={}, attempt={}, retryInMs={}, error={}",
                            group,entry.topic(),entry.partition(),entry.offset(),attempts,delayMs,retry.getClass().getSimpleName());
                }
                if (failure==null) failure=new IllegalStateException("Kafka partition left unacknowledged",retry);
            }
        }
        try {
            if (!committed.isEmpty()) consumer.commitSync(committed,Duration.ofSeconds(4));
        } catch (RuntimeException noAck) {
            // Rejoin with a fresh consumer position on the next poll; never trust an unsuccessful commit.
            var topics=consumer.subscription();
            consumer.unsubscribe();
            consumer.subscribe(topics,rebalance);
            throw noAck;
        }
        if (failure!=null) throw failure;
    }

    private void handle(ConsumerRecord<String,String> entry) throws PollingRelay.SendFailed {
        String reason;
        try {
            if (java.util.Objects.requireNonNull(handler.record(entry))==Disposition.APPLIED) return;
            reason="REJECTED";
        } catch (DataAccessException failure) {
            // Commit failures, resource outages and unknown SQL errors do not justify skipping a record.
            if (!(failure.getMostSpecificCause() instanceof SQLException sql)
                    || sql.getSQLState()==null || !INVALID_RECORD_STATES.contains(sql.getSQLState())) throw failure;
            reason="INVALID_DATA";
        }
        var position=entry.topic()+":"+entry.partition()+":"+entry.offset();
        var id=UUID.nameUUIDFromBytes(position.getBytes(StandardCharsets.UTF_8));
        // Leave the original in its source topic and send only a reference.
        sender.send(new Outbox.Event(id,entry.topic()+".dlq",position,1,reason+":"+position));
        LOG.warn("Kafka record parked: group={}, reason={}, position={}",group,reason,position);
    }

    public synchronized void tick() {
        try { once(); }
        catch (RuntimeException retry) {
            if (retries.isEmpty()) LOG.warn("Kafka consumer poll/commit failed: group={}, error={}",group,retry.getClass().getSimpleName());
        }
        logDiagnostics();
    }

    /** Lag is measured from the group commit, not the fetched client position. Null means unavailable. */
    public synchronized Map<TopicPartition,PartitionStatus> diagnostics() {
        var partitions=consumer.assignment();
        if (partitions.isEmpty()) return Map.of();
        Map<TopicPartition,Long> lags=new HashMap<>();
        try {
            var end=consumer.endOffsets(partitions,DIAGNOSTIC_TIMEOUT);
            var committed=consumer.committed(partitions,DIAGNOSTIC_TIMEOUT);
            var withoutCommit=new HashSet<>(partitions);
            withoutCommit.removeIf(partition -> committed.get(partition)!=null);
            var start=withoutCommit.isEmpty()?Map.<TopicPartition,Long>of():consumer.beginningOffsets(withoutCommit,DIAGNOSTIC_TIMEOUT);
            partitions.forEach(partition -> {
                var offset=committed.get(partition);
                lags.put(partition,Math.max(0,end.get(partition)-(offset==null?start.get(partition):offset.offset())));
            });
        } catch (org.apache.kafka.common.KafkaException unavailable) {
            LOG.warn("Kafka consumer lag unavailable: group={}, error={}",group,unavailable.getClass().getSimpleName());
        }
        var result=new HashMap<TopicPartition,PartitionStatus>();
        for (var partition:partitions) {
            var retry=retries.get(partition);
            result.put(partition,retry==null?new PartitionStatus(State.RUNNING,0,null,lags.get(partition))
                    :new PartitionStatus(retry.exhausted()?State.INTERVENTION_REQUIRED:State.RETRYING,
                            retry.attempts(),retry.offset(),lags.get(partition)));
        }
        return Map.copyOf(result);
    }

    private void logDiagnostics() {
        long now=System.nanoTime();
        if (lastDiagnostic!=null && now-lastDiagnostic<DIAGNOSTIC_INTERVAL) return;
        if (consumer.assignment().isEmpty()) return;
        lastDiagnostic=now;
        diagnostics().forEach((partition,status) -> LOG.info(
                "Kafka consumer status: group={}, topic={}, partition={}, state={}, attempts={}, blockedOffset={}, lag={}",
                group,partition.topic(),partition.partition(),status.state(),status.attempts(),status.blockedOffset(),status.lag()));
    }

    public static UUID eventId(ConsumerRecord<?,?> entry) {
        var headers=entry.headers().headers("event-id").iterator();
        if (!headers.hasNext()) throw new IllegalArgumentException("Missing Kafka event ID");
        var bytes=headers.next().value();
        if (headers.hasNext() || bytes==null || bytes.length!=36) throw new IllegalArgumentException("Invalid Kafka event ID");
        var value=new String(bytes,StandardCharsets.US_ASCII);
        var id=UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Invalid Kafka event ID");
        return id;
    }

    @Override public synchronized void close() { consumer.close(Duration.ofSeconds(3)); }
}
