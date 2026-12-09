package com.mikhail.events;

import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/** At-least-once: a rollback after Kafka ACK deliberately leaves the same envelope pending. */
public final class PollingRelay {
    @FunctionalInterface public interface Sender { void send(Outbox.Event event) throws SendFailed; }
    public static final class SendFailed extends Exception {
        public SendFailed(Throwable cause) { super(cause); }
    }
    public enum Publication { ALLOW, SUPPRESS, RETRY }
    private final java.util.function.Function<Outbox.Event,Publication> guard;
    private final Outbox outbox;
    private final TransactionTemplate tx;
    private final Sender sender;
    private final int maxAttempts;

    public PollingRelay(Outbox outbox, TransactionTemplate tx, Sender sender, int maxAttempts) {
        this(outbox,tx,sender,maxAttempts,event -> Publication.ALLOW);
    }

    public PollingRelay(Outbox outbox, TransactionTemplate tx, Sender sender, int maxAttempts,
                        java.util.function.Function<Outbox.Event,Publication> guard) {
        this.guard=guard;
        this.outbox=outbox; this.tx=tx; this.sender=sender;
        if (maxAttempts < 1 || maxAttempts > 20) throw new IllegalArgumentException("Invalid relay attempt budget");
        this.maxAttempts=maxAttempts;
    }

    public Outbox.Backlog backlog() { return outbox.backlog(); }

    public boolean once() {
        return Boolean.TRUE.equals(tx.execute(status -> outbox.lockNext().map(pending -> {
            switch (guard.apply(pending.event())) {
                case SUPPRESS -> { outbox.suppress(pending.event().id()); return true; }
                case RETRY -> { outbox.defer(pending.event().id()); return true; }
                case ALLOW -> { /* same at-least-once path */ }
            }
            try {
                sender.send(pending.event());
            } catch (SendFailed failed) {
                outbox.failed(pending,maxAttempts);
                LoggerFactory.getLogger(PollingRelay.class).warn("Outbox publish failed: topic={}, event={}, attempt={}, parked={}",
                        pending.event().topic(),pending.event().id(),pending.attempts()+1,pending.attempts()+1>=maxAttempts);
                return true;
            }
            outbox.published(pending.event().id());
            return true;
        }).orElse(false)));
    }
}
