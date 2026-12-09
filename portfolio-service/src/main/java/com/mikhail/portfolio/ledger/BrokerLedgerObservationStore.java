package com.mikhail.portfolio.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Internal evidence storage. A saved observation is not a confirmed economic operation. */
@Service
public class BrokerLedgerObservationStore {
    private final JdbcClient jdbc;

    public BrokerLedgerObservationStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public enum Environment { SANDBOX, PRODUCTION }

    public record Scope(String broker, Environment environment, String externalAccountRef) {
        public Scope {
            requireText(broker, "Broker");
            Objects.requireNonNull(environment, "Broker environment is required");
            requireText(externalAccountRef, "External account reference");
        }
    }

    /** An asserted ID role in this observation, not an accepted link to a local operation. */
    public record ExternalRef(String role, String value) {
        public ExternalRef {
            requireText(role, "External ID role");
            requireText(value, "External ID value");
        }
    }

    public record OriginalPayment(String currency, String amountText) {
        public OriginalPayment {
            requireText(currency, "Original payment currency");
            if (amountText == null || !amountText.matches("-?(0|[1-9][0-9]*)([.][0-9]+)?")) {
                throw new IllegalArgumentException("Original payment must be a plain decimal string");
            }
        }
    }

    /** The trusted caller supplies the observation and request context, without credentials or authorisation headers. */
    public record Input(String method, String requestContext, String sourceStatus, String sourceTimeText,
                        String payloadFormat, byte[] payload, Optional<OriginalPayment> payment, Set<ExternalRef> refs) {
        public Input {
            requireText(method, "Source method");
            requireText(requestContext, "Request context");
            requireText(payloadFormat, "Payload format");
            if (payload == null || payload.length == 0) {
                throw new IllegalArgumentException("Raw payload is required");
            }
            payload = payload.clone();
            Objects.requireNonNull(payment, "Original payment presence must be explicit");
            refs = Set.copyOf(refs);
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    public record Observation(UUID id, Scope scope, OffsetDateTime receivedAt, Input input) {}

    @Transactional
    public UUID append(long ownerId, UUID accountId, Scope scope, Input input) {
        return append(ownerId,accountId,scope,input,UUID.randomUUID());
    }

    /** The trusted receiver preserves the delivered evidence identifier. Ordinary callers allocate it locally. */
    public UUID append(long ownerId, UUID accountId, Scope scope, Input input, UUID id) {
        Objects.requireNonNull(id);
        var ledgerId = jdbc.sql("""
                SELECT s.ledger_id FROM ledger_broker_scope s
                JOIN account_ledger l ON l.id = s.ledger_id
                JOIN ledger_account a ON a.id = l.account_id
                JOIN ledger_broker_account_ref r ON r.ledger_id = s.ledger_id
                WHERE a.id = :account AND a.owner_id = :owner AND s.broker = :broker
                    AND s.environment = :environment AND r.external_account_ref = :externalRef
                """).param("account", accountId).param("owner", ownerId).param("broker", scope.broker())
                .param("environment", scope.environment().name()).param("externalRef", scope.externalAccountRef())
                .query(UUID.class).optional().orElseThrow(() -> new NoSuchElementException("Verified broker scope not found"));
        jdbc.sql("""
                INSERT INTO ledger_broker_observation (id, ledger_id, external_account_ref, source_method,
                    request_context, source_status, source_time_text, payload_format, payload,
                    original_payment_currency, original_payment_text)
                VALUES (:id, :ledger, :externalRef, :method, :requestContext, :status, :sourceTime, :format, :payload,
                    :currency, :amount)
                """).param("id", id).param("ledger", ledgerId).param("externalRef", scope.externalAccountRef())
                .param("method", input.method()).param("requestContext", input.requestContext()).param("status", input.sourceStatus())
                .param("sourceTime", input.sourceTimeText()).param("format", input.payloadFormat()).param("payload", input.payload())
                .param("currency", input.payment().map(OriginalPayment::currency).orElse(null))
                .param("amount", input.payment().map(OriginalPayment::amountText).orElse(null)).update();
        for (var ref : input.refs()) {
            jdbc.sql("""
                    INSERT INTO ledger_observation_external_ref (observation_id, id_role, external_id)
                    VALUES (:id, :role, :value)
                    """).param("id", id).param("role", ref.role()).param("value", ref.value()).update();
        }
        return id;
    }

    @Transactional(readOnly = true)
    public Optional<Observation> find(long ownerId, UUID accountId, UUID observationId) {
        var row = jdbc.sql("""
                SELECT o.id, s.broker, s.environment, o.external_account_ref, o.received_at, o.source_method,
                    o.request_context, o.source_status, o.source_time_text, o.payload_format, o.payload,
                    o.original_payment_currency, o.original_payment_text
                FROM ledger_broker_observation o JOIN ledger_broker_scope s ON s.ledger_id = o.ledger_id
                JOIN account_ledger l ON l.id = o.ledger_id JOIN ledger_account a ON a.id = l.account_id
                WHERE o.id = :id AND a.id = :account AND a.owner_id = :owner
                """).param("id", observationId).param("account", accountId).param("owner", ownerId)
                .query((rs, index) -> {
                    var payment = Optional.ofNullable(rs.getString("original_payment_text"));
                    var currency = rs.getString("original_payment_currency");
                    return new Observation(rs.getObject("id", UUID.class),
                            new Scope(rs.getString("broker"), Environment.valueOf(rs.getString("environment")),
                                    rs.getString("external_account_ref")), rs.getObject("received_at", OffsetDateTime.class),
                            new Input(rs.getString("source_method"), rs.getString("request_context"), rs.getString("source_status"),
                                    rs.getString("source_time_text"), rs.getString("payload_format"), rs.getBytes("payload"),
                                    payment.map(value -> new OriginalPayment(currency, value)), Set.of()));
                }).optional();
        return row.map(observation -> {
            var refs = jdbc.sql("""
                    SELECT id_role, external_id FROM ledger_observation_external_ref WHERE observation_id = :id
                    """).param("id", observation.id()).query((rs, index) -> new ExternalRef(rs.getString(1), rs.getString(2))).set();
            var input = observation.input();
            return new Observation(observation.id(), observation.scope(), observation.receivedAt(),
                    new Input(input.method(), input.requestContext(), input.sourceStatus(), input.sourceTimeText(),
                            input.payloadFormat(), input.payload(), input.payment(), refs));
        });
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
