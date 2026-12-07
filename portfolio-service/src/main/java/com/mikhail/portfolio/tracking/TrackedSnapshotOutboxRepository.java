package com.mikhail.portfolio.tracking;

import com.mikhail.common.events.TrackedInstrumentsChangedV1;
import com.mikhail.events.Outbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
class TrackedSnapshotOutboxRepository {
    private final Outbox outbox;
    private final ObjectMapper json;

    TrackedSnapshotOutboxRepository(JdbcClient jdbc, ObjectMapper json) {
        this.outbox = new Outbox(jdbc, "portfolio_outbox");
        this.json = json;
    }

    void append(TrackedInstrumentsChangedV1 event) {
        outbox.append(new Outbox.Event(event.eventId(), TrackedInstrumentsChangedV1.TOPIC,
                event.partitionKey(), event.throughSeq(), json.writeValueAsString(event)));
    }
}
