package com.mikhail.brokersync;

import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.Inbox;
import com.mikhail.events.KafkaInboxPoller;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.UUID;

@Service
public class ImportAckInbox {
    private final Inbox inbox;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public ImportAckInbox(JdbcClient jdbc,TransactionTemplate tx,ObjectMapper json) {
        this.jdbc=jdbc; this.tx=tx; this.json=json; this.inbox=new Inbox(jdbc,"broker_sync.ack_inbox");
    }

    public KafkaInboxPoller.Disposition record(ConsumerRecord<String,String> entry) {
        var rejected=KafkaInboxPoller.Disposition.REJECTED;
        BrokerImportV1.Ack ack;
        try {
            if (!BrokerImportV1.ACK.equals(entry.topic()) || entry.value()==null || entry.value().length()>8192) return rejected;
            ack=json.readValue(entry.value(),BrokerImportV1.Ack.class);
            if (ack==null || ack.schemaVersion()!=1 || !KafkaInboxPoller.eventId(entry).equals(ack.eventId())
                    || ack.accountId()==null || !ack.accountId().toString().equals(entry.key()) || ack.runId()==null
                    || ack.sourceEventId()==null || ack.generation()<1 || !BrokerImportV1.hex(ack.sourceDigest())
                    || ack.status()==null || !Set.of("received","partial","applied").contains(ack.status())) return rejected;
        } catch (IllegalArgumentException | JacksonException invalid) { return rejected; }
        return tx.execute(status -> {
            var generation=jdbc.sql("SELECT generation FROM broker_sync.import_account WHERE account_id=:id FOR UPDATE")
                    .param("id",ack.accountId()).query(Long.class).optional();
            if (generation.isEmpty() || generation.get()!=ack.generation()) return rejected;
            var row=jdbc.sql("SELECT payload FROM broker_sync.outbox WHERE event_id=:event AND partition_key=:key AND topic IN (:topics)")
                    .param("event",ack.sourceEventId()).param("key",entry.key())
                    .param("topics",Set.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL)).query(String.class).optional();
            if (row.isEmpty()) return rejected;
            var source=json.readValue(row.get(),BrokerImportV1.class);
            if (!ack.runId().equals(source.runId()) || ack.generation()!=source.generation() || !ack.sourceDigest().equals(source.digest())) return rejected;
            var prior=jdbc.sql("SELECT outcome FROM broker_sync.import_ack WHERE source_event_id=:id").param("id",ack.sourceEventId()).query(String.class).optional();
            boolean forward=prior.isPresent() && prior.get().equals("partial") && ack.status().equals("applied");
            boolean late=prior.isPresent() && prior.get().equals("applied") && ack.status().equals("partial");
            if (prior.isPresent() && !prior.get().equals(ack.status()) && !forward && !late) return rejected;
            if (inbox.observe(ack.eventId(),entry.key(),entry.value())==Inbox.Seen.CONFLICT) return rejected;
            if (late) return KafkaInboxPoller.Disposition.APPLIED;
            jdbc.sql("""
                    INSERT INTO broker_sync.import_ack AS prior(source_event_id,outcome) VALUES(:id,:status)
                    ON CONFLICT (source_event_id) DO UPDATE SET outcome=EXCLUDED.outcome
                    WHERE prior.outcome='partial' AND EXCLUDED.outcome='applied'
                    """)
                    .param("id",ack.sourceEventId()).param("status",ack.status()).update();
            return KafkaInboxPoller.Disposition.APPLIED;
        });
    }
}
