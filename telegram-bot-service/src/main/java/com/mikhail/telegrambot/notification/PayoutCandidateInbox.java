package com.mikhail.telegrambot.notification;

import com.mikhail.common.events.PayoutCandidateV1;
import com.mikhail.events.Inbox;
import com.mikhail.events.KafkaInboxPoller;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class PayoutCandidateInbox {
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public PayoutCandidateInbox(JdbcClient jdbc,TransactionTemplate tx,ObjectMapper json) {
        this.jdbc=jdbc; this.tx=tx; this.json=json;
    }

    public KafkaInboxPoller.Disposition kafka(ConsumerRecord<String,String> entry) {
        try {
            if (!PayoutCandidateV1.TOPIC.equals(entry.topic()) || entry.value()==null || entry.value().length()>8192) return KafkaInboxPoller.Disposition.REJECTED;
            var candidate=json.readValue(entry.value(),PayoutCandidateV1.class);
            if (candidate==null || !candidate.shape() || !candidate.key().equals(entry.key())
                    || !KafkaInboxPoller.eventId(entry).equals(candidate.eventId())) return KafkaInboxPoller.Disposition.REJECTED;
            return accept(candidate);
        } catch (IllegalArgumentException | JacksonException invalid) { return KafkaInboxPoller.Disposition.REJECTED; }
    }

    /** Shared Kafka/REST acceptance; no external send takes place inside the transaction. */
    public KafkaInboxPoller.Disposition accept(PayoutCandidateV1 candidate) {
        var rejected=KafkaInboxPoller.Disposition.REJECTED;
        var applied=KafkaInboxPoller.Disposition.APPLIED;
        if (candidate==null || !candidate.shape()) return rejected;
        if (!"live".equals(candidate.mode())) return applied;
        return tx.execute(status -> {
            var digest=Inbox.hash(json.writeValueAsString(candidate));
            try {
                jdbc.sql("INSERT INTO payout_event_inbox(event_id,content_digest) VALUES(:id,:digest)")
                        .param("id",candidate.eventId()).param("digest",digest).update();
            } catch (DuplicateKeyException duplicate) {
                var saved=jdbc.sql("SELECT content_digest FROM payout_event_inbox WHERE event_id=:id")
                        .param("id",candidate.eventId()).query(String.class).single();
                return saved.equals(digest)?applied:rejected;
            }
            try {
                jdbc.sql("INSERT INTO payout_candidates(owner_id,effect_id,kind) VALUES(:owner,:effect,:kind)")
                        .param("owner",candidate.ownerId()).param("effect",candidate.effectId()).param("kind",candidate.kind()).update();
            } catch (DuplicateKeyException duplicateEffect) {
                // A new envelope can refer to an already accepted effect; never duplicate delivery intent.
            }
            return applied;
        });
    }
}
