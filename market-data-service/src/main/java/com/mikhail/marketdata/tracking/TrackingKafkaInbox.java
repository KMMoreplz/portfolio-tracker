package com.mikhail.marketdata.tracking;

import com.mikhail.common.events.TrackedInstrumentsChangedV1;
import com.mikhail.events.Inbox;
import com.mikhail.events.KafkaInboxPoller;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
class TrackingKafkaInbox {
    static final String NAMESPACE="portfolio-verified-listings-v2";
    private final JdbcClient jdbc;
    private final Inbox inbox;
    private final ObjectReader json;
    private final TransactionTemplate tx;
    private final UUID epoch;

    TrackingKafkaInbox(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx,
                      @Value("${market-data.portfolio-shadow.epoch:}") String epoch) {
        this.jdbc=jdbc; this.inbox=new Inbox(jdbc,"market_data.tracking_event_inbox"); this.tx=tx;
        this.json=json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.epoch=epoch.isBlank() ? null : UUID.fromString(epoch);
    }

    KafkaInboxPoller.Disposition record(ConsumerRecord<String,String> entry) {
        var rejected=KafkaInboxPoller.Disposition.REJECTED;
        UUID id;
        long sequence;
        try {
            if (entry.value()==null || entry.value().length()>8192 || !TrackedInstrumentsChangedV1.TOPIC.equals(entry.topic())) return rejected;
            id=KafkaInboxPoller.eventId(entry);
            var n=json.readTree(entry.value());
            if (n==null || !n.isObject()) return rejected;
            for (var field:List.of("namespace","epoch","eventId","correlationId","mode","confirmedAsOf","setDigest")) {
                if (!n.path(field).isTextual()) return rejected;
            }
            if (!n.path("schemaVersion").isIntegralNumber() || !n.path("schemaVersion").canConvertToInt()
                    || n.path("schemaVersion").intValue()!=1 || !n.path("throughSeq").isIntegralNumber()
                    || !n.path("throughSeq").canConvertToLong()) return rejected;
            sequence=n.path("throughSeq").longValue();
            if (epoch==null || !epoch.toString().equals(n.path("epoch").asText()) || !NAMESPACE.equals(n.path("namespace").asText())
                    || !(NAMESPACE+":"+epoch).equals(entry.key()) || !id.toString().equals(n.path("eventId").asText())
                    || sequence<=0 || !List.of("live","bootstrap","replay").contains(n.path("mode").asText())
                    || !n.path("setDigest").asText().matches("[0-9a-f]{64}")) return rejected;
            var correlation=n.path("correlationId").asText();
            if (!UUID.fromString(correlation).toString().equals(correlation)) return rejected;
            Instant.parse(n.path("confirmedAsOf").asText());
        } catch (JacksonException | IllegalArgumentException | java.time.DateTimeException invalid) { return rejected; }
        return tx.execute(status -> {
            var seen=inbox.observe(id,entry.key(),entry.value());
            if (seen==Inbox.Seen.CONFLICT) return rejected;
            if (seen==Inbox.Seen.FIRST) jdbc.sql("""
                    INSERT INTO market_data.tracking_event_watermark AS prior(namespace,epoch,required_sequence)
                    VALUES (:ns,:epoch,:seq) ON CONFLICT(namespace,epoch) DO UPDATE
                       SET required_sequence=EXCLUDED.required_sequence WHERE prior.required_sequence<EXCLUDED.required_sequence
                    """).param("ns",NAMESPACE).param("epoch",epoch).param("seq",sequence).update();
            return KafkaInboxPoller.Disposition.APPLIED;
        });
    }

    long required(UUID configuredEpoch) {
        return jdbc.sql("SELECT required_sequence FROM market_data.tracking_event_watermark WHERE namespace=:ns AND epoch=:epoch")
                .param("ns",NAMESPACE).param("epoch",configuredEpoch).query(Long.class).optional().orElse(0L);
    }
}
