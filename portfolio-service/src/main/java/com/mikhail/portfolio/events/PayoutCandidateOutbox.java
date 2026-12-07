package com.mikhail.portfolio.events;

import com.mikhail.common.events.PayoutCandidateV1;
import com.mikhail.events.Outbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

@Repository
public class PayoutCandidateOutbox {
    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final ObjectMapper json;

    public PayoutCandidateOutbox(JdbcClient jdbc,ObjectMapper json) {
        this.jdbc=jdbc; this.json=json; this.outbox=new Outbox(jdbc,"portfolio_outbox");
    }

    /** The caller must be at first durable confirmation, with independently proved novelty and subscription. */
    @Transactional(propagation=Propagation.MANDATORY)
    public boolean firstConfirmed(long owner,UUID operation,String kind,String mode,boolean noveltyProved,boolean subscribed) {
        if (!"live".equals(mode) || !noveltyProved || !subscribed) return false;
        var event=new PayoutCandidateV1(1,UUID.randomUUID(),owner,operation,kind,mode);
        if (!event.shape()) return false;
        int inserted=jdbc.sql("""
                INSERT INTO payout_notification_candidate(owner_id,effect_id,kind,route,event_id)
                SELECT :owner,:op,:kind,'telegram',:event
                FROM ledger_operation op JOIN account_ledger l ON l.id=op.ledger_id
                JOIN ledger_account a ON a.id=l.account_id
                JOIN telegram_binding b ON b.user_id=a.owner_id
                WHERE a.owner_id=:owner AND op.id=:op AND op.status='CONFIRMED' AND op.kind=:operationKind
                  AND b.expires_at>statement_timestamp()
                ON CONFLICT (owner_id,effect_id,kind,route) DO NOTHING
                """).param("owner",owner).param("op",operation).param("kind",kind).param("event",event.eventId())
                .param("operationKind",kind.equals("dividend")?"DIVIDEND":"COUPON").update();
        if (inserted==0) return false;
        long sequence=jdbc.sql("SELECT nextval('payout_notification_sequence')").query(Long.class).single();
        outbox.append(new Outbox.Event(event.eventId(),PayoutCandidateV1.TOPIC,event.key(),sequence,json.writeValueAsString(event)));
        return true;
    }
}
