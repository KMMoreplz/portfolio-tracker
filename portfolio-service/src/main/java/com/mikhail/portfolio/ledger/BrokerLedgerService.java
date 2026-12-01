package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef;
import com.mikhail.portfolio.ledger.ManualLedgerService.BondTrade;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.CurrencyExchange;
import com.mikhail.portfolio.ledger.ManualLedgerService.DividendTax;
import com.mikhail.portfolio.ledger.ManualLedgerService.Nominal;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import com.mikhail.portfolio.ledger.ManualLedgerService.Sale;
import com.mikhail.portfolio.ledger.ManualLedgerService.StandaloneCashKind;
import com.mikhail.portfolio.ledger.ManualLedgerService.Target;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** Internal entry point for already adjudicated facts. Raw feeds and HTTP clients do not confirm facts. */
@Service
public class BrokerLedgerService {
    private final JdbcClient jdbc;
    private final ManualLedgerRepository repository;
    private final ManualLedgerService postings;
    private final ObjectMapper json;

    public BrokerLedgerService(JdbcClient jdbc, ManualLedgerRepository repository, ManualLedgerService postings, ObjectMapper json) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.postings = postings;
        this.json = json;
    }

    public enum Status { CONFIRMED, PARTIAL, CONFLICT, UNSUPPORTED }
    public enum Component { CASH, INSTRUMENT, FEE, DIVIDEND_TAX, ACCRUED_INTEREST, FX_DEBIT, FX_CREDIT, BOND_EVENT }
    public enum OriginMode { OBSERVED, DERIVED }
    public enum CashKind { DEPOSIT, WITHDRAWAL, COUPON, ACCOUNT_FEE, TAX_PAYMENT, TAX_REFUND, BOND_PRINCIPAL_CREDIT }

    public sealed interface Fact permits CashFact, Dividend, Buy, Sell, Bond, Amortization, Redemption, Exchange {}
    public record CashFact(CashKind kind, Cash cash) implements Fact {}
    public record Dividend(Cash cash, Optional<DividendTax> tax) implements Fact {}
    public record Buy(Purchase trade) implements Fact {}
    public record Sell(Sale trade) implements Fact {}
    public record Bond(BondTrade trade) implements Fact {}
    public record Amortization(long instrumentId, LocalDate effectDate, Nominal before, Nominal after) implements Fact {}
    public record Redemption(long instrumentId, LocalDate effectDate, LocalDate settlementDate,
                             Nominal before, BigDecimal quantity) implements Fact {}
    public record Exchange(CurrencyExchange exchange) implements Fact {}

    /** The caller issues a stable local decision ID only after deciding the identity; no external ID is a posting key. */
    public record Evidence(UUID decisionId, UUID observationId, String basis, List<ExternalRef> links) {
        public Evidence {
            Objects.requireNonNull(decisionId, "Local decision ID is required");
            Objects.requireNonNull(observationId, "Observation ID is required");
            requireText(basis, "Decision basis");
            links = links.stream().distinct().sorted(Comparator.comparing(ExternalRef::role).thenComparing(ExternalRef::value)).toList();
        }
    }

    public record Origin(Component component, UUID observationId, OriginMode mode, String field,
                         String ruleVersion, String inputs) {
        public Origin {
            Objects.requireNonNull(component);
            Objects.requireNonNull(observationId);
            Objects.requireNonNull(mode);
            requireText(field, "Source field");
            if (mode == OriginMode.DERIVED) {
                requireText(ruleVersion, "Calculation rule version");
                requireText(inputs, "Calculation inputs");
            } else if (ruleVersion != null || inputs != null) {
                throw new IllegalArgumentException("Observed values do not have a calculation rule");
            }
        }
    }

    public record Review(Evidence evidence, Status status, UUID operationId, OffsetDateTime decidedAt, Component conflictingComponent) {}
    public record OperationEvidence(UUID operationId, String source, String status, String recordedStatus, String kind,
                                    List<Origin> origins, List<Review> decisions) {}
    public enum CashStatus { CONFIRMED_FACTS_ONLY, CONFLICT }
    public record CurrencyCash(CashStatus status, String confirmedSubtotal, String confirmedTotal) {}
    public record CashSnapshot(LocalDate asOf, CashStatus status, Map<String, CurrencyCash> currencies) {}
    private record Prior(UUID operationId, String hash) {}
    private record Application(String factType, Fact fact, List<Origin> origins) {}
    private record Fingerprint(Evidence evidence, Status status, UUID operation, String relation, Component conflictingComponent,
                               Application application) {}

    @Transactional
    public UUID confirm(long ownerId, UUID accountId, Evidence evidence, Fact fact, List<Origin> origins) {
        UUID ledgerId = requireBrokerJournal(ownerId, accountId);
        var ordered = origins.stream().sorted(Comparator.comparing(Origin::component)).toList();
        var application = new Application(fact.getClass().getSimpleName(), fact, ordered);
        var hash = fingerprint(new Fingerprint(evidence, Status.CONFIRMED, null, null, null, application));
        var applicationHash = fingerprint(application);
        repository.lockTrades(ledgerId);
        var prior = prior(ledgerId, evidence.decisionId(), hash);
        if (prior.isPresent()) return prior.get().operationId();
        requireObservation(ledgerId, evidence.observationId());
        for (var origin : ordered) requireObservation(ledgerId, origin.observationId());
        // Decision IDs describe requests. Application identity excludes those IDs and uses the scoped source components.
        var applied = jdbc.sql("""
                SELECT operation_id FROM ledger_broker_decision WHERE ledger_id = :ledger AND application_sha256 = :application
                """).param("ledger", ledgerId).param("application", applicationHash).query(UUID.class).optional();
        if (applied.isPresent()) {
            insertDecision(ledgerId, evidence, Status.CONFIRMED, applied.get(), hash, null, null);
            return applied.get();
        }
        UUID operation = apply(new Target(ownerId, ledgerId, ManualLedgerService.Source.BROKER), fact);
        insertDecision(ledgerId, evidence, Status.CONFIRMED, operation, hash, applicationHash, null);
        for (var origin : ordered) {
            jdbc.sql("""
                    INSERT INTO ledger_component_origin (ledger_id, operation_id, component, observation_id, mode, source_field,
                        rule_version, inputs) VALUES (:ledger, :op, :component, :observation, :mode, :field, :rule, :inputs)
                    """).param("ledger", ledgerId).param("op", operation).param("component", origin.component().name())
                    .param("observation", origin.observationId()).param("mode", origin.mode().name()).param("field", origin.field())
                    .param("rule", origin.ruleVersion()).param("inputs", origin.inputs()).update();
        }
        return operation;
    }

    /** Adds a scoped link, repeat evidence or an unresolved assessment without posting another monetary effect. */
    @Transactional
    public UUID review(long ownerId, UUID accountId, Evidence evidence, Status status, UUID existingOperation) {
        Objects.requireNonNull(status, "Review status is required");
        if (status == Status.CONFIRMED && existingOperation == null) {
            throw new IllegalArgumentException("A confirmed link requires a local operation");
        }
        UUID ledgerId = requireBrokerJournal(ownerId, accountId);
        repository.lockTrades(ledgerId);
        Component target = status == Status.CONFLICT && existingOperation != null ? onlyComponent(ledgerId, existingOperation) : null;
        return recordReview(ledgerId, evidence, status, existingOperation, target);
    }

    /** Use when evidence proves an accepted component is in dispute, not merely when an unverified claim disagrees. */
    @Transactional
    public UUID reviewComponentConflict(long ownerId, UUID accountId, Evidence evidence, UUID operation, Component component) {
        Objects.requireNonNull(operation, "A component conflict requires a local operation");
        Objects.requireNonNull(component, "A component conflict requires a target component");
        UUID ledgerId = requireBrokerJournal(ownerId, accountId);
        repository.lockTrades(ledgerId);
        return recordReview(ledgerId, evidence, Status.CONFLICT, operation, component);
    }

    private UUID recordReview(UUID ledgerId, Evidence evidence, Status status, UUID existingOperation, Component target) {
        String hash = fingerprint(new Fingerprint(evidence, status, existingOperation, null, target, null));
        if (prior(ledgerId, evidence.decisionId(), hash).isEmpty()) {
            requireObservation(ledgerId, evidence.observationId());
            insertDecision(ledgerId, evidence, status, existingOperation, hash, null, target);
        }
        return evidence.decisionId();
    }

    private Component onlyComponent(UUID ledgerId, UUID operation) {
        var targets = jdbc.sql("""
                SELECT component FROM ledger_component_origin WHERE operation_id = :op AND ledger_id = :ledger
                """).param("op", operation).param("ledger", ledgerId).query(String.class).list();
        if (targets.isEmpty()) throw new NoSuchElementException("Accepted operation not found on the journal");
        if (targets.size() != 1) throw new IllegalArgumentException("Conflict requires an explicit target component");
        return Component.valueOf(targets.getFirst());
    }

    /** Links an independently confirmed receipt; neither this nor a replay adds money. */
    @Transactional
    public UUID linkPrincipalReceipt(long ownerId, UUID accountId, Evidence evidence, UUID effect, UUID receipt) {
        UUID ledgerId = requireBrokerJournal(ownerId, accountId);
        Objects.requireNonNull(effect, "Principal event is required");
        Objects.requireNonNull(receipt, "Principal receipt is required");
        String hash = fingerprint(new Fingerprint(evidence, Status.CONFIRMED, receipt, "BOND_PRINCIPAL_LINK:" + effect, null, null));
        repository.lockTrades(ledgerId);
        if (prior(ledgerId, evidence.decisionId(), hash).isPresent()) return evidence.decisionId();
        requireObservation(ledgerId, evidence.observationId());
        if (!repository.hasBondPrincipalEffect(ledgerId, effect) || !repository.hasBondPrincipalReceipt(ledgerId, receipt)) {
            throw new NoSuchElementException("Principal event or receipt not found on the journal");
        }
        if (!repository.linkBondPrincipalCash(ownerId, effect, receipt)) {
            throw new IllegalArgumentException("Principal receipt already linked; correction requires replay");
        }
        insertDecision(ledgerId, evidence, Status.CONFIRMED, receipt, hash, null, null);
        return evidence.decisionId();
    }

    @Transactional(readOnly = true)
    public Optional<Review> reviewDetails(long ownerId, UUID accountId, UUID decisionId) {
        return jdbc.sql("""
                SELECT d.id, d.observation_id, d.status, d.basis, d.operation_id, d.decided_at, d.conflicting_component
                FROM ledger_broker_decision d JOIN account_ledger l ON l.id = d.ledger_id
                JOIN ledger_account a ON a.id = l.account_id
                WHERE a.owner_id = :owner AND a.id = :account AND d.id = :id
                """).param("owner", ownerId).param("account", accountId).param("id", decisionId)
                .query((rs, row) -> new Review(new Evidence(rs.getObject("id", UUID.class),
                        rs.getObject("observation_id", UUID.class), rs.getString("basis"), List.of()),
                        Status.valueOf(rs.getString("status")), rs.getObject("operation_id", UUID.class),
                        rs.getObject("decided_at", OffsetDateTime.class), component(rs.getString("conflicting_component"))))
                .optional().map(this::withLinks);
    }

    @Transactional(readOnly = true)
    public Optional<OperationEvidence> operationEvidence(long ownerId, UUID accountId, UUID operationId) {
        var header = jdbc.sql("""
                SELECT o.source, o.status, o.kind FROM ledger_operation o JOIN account_ledger l ON l.id = o.ledger_id
                JOIN ledger_account a ON a.id = l.account_id WHERE a.owner_id = :owner AND a.id = :account AND o.id = :id
                """).param("owner", ownerId).param("account", accountId).param("id", operationId)
                .query((rs, row) -> new OperationEvidence(operationId, rs.getString("source"), rs.getString("status"),
                        rs.getString("status"), rs.getString("kind"), List.of(), List.of())).optional();
        return header.map(operation -> {
            var origins = jdbc.sql("""
                    SELECT component, observation_id, mode, source_field, rule_version, inputs FROM ledger_component_origin
                    WHERE operation_id = :id ORDER BY component
                    """).param("id", operationId).query((rs, row) -> new Origin(Component.valueOf(rs.getString("component")),
                    rs.getObject("observation_id", UUID.class), OriginMode.valueOf(rs.getString("mode")),
                    rs.getString("source_field"), rs.getString("rule_version"), rs.getString("inputs"))).list();
            var decisions = jdbc.sql("""
                    SELECT id, observation_id, status, basis, decided_at, conflicting_component FROM ledger_broker_decision
                    WHERE operation_id = :id ORDER BY decided_at, id
                    """).param("id", operationId).query((rs, row) -> new Review(new Evidence(rs.getObject("id", UUID.class),
                    rs.getObject("observation_id", UUID.class), rs.getString("basis"), List.of()),
                    Status.valueOf(rs.getString("status")), operationId,
                    rs.getObject("decided_at", OffsetDateTime.class), component(rs.getString("conflicting_component"))))
                    .list().stream().map(this::withLinks).toList();
            var status = decisions.stream().anyMatch(decision -> decision.conflictingComponent() != null)
                    ? Status.CONFLICT.name() : operation.recordedStatus();
            return new OperationEvidence(operationId, operation.source(), status, operation.recordedStatus(), operation.kind(), origins, decisions);
        });
    }

    /** Strict internal reader: consumers that can represent incomplete values should use cashSnapshot. */
    @Transactional(readOnly = true)
    public Map<String, BigDecimal> confirmedCash(long ownerId, UUID accountId, LocalDate asOf) {
        var snapshot = cashSnapshot(ownerId, accountId, asOf);
        if (snapshot.status() == CashStatus.CONFLICT) {
            throw new IllegalStateException("Confirmed cash is unavailable for the slice because of a component conflict");
        }
        return snapshot.currencies().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                row -> new BigDecimal(row.getValue().confirmedTotal())));
    }

    /** Reports proven money only. A currency affected by a conflict has no confirmed total. */
    @Transactional(readOnly = true)
    public CashSnapshot cashSnapshot(long ownerId, UUID accountId, LocalDate asOf) {
        ManualLedgerService.validateDate(asOf, "Cash snapshot requires a cutoff date");
        var ledgerId = requireBrokerJournal(ownerId, accountId);
        var currencies = jdbc.sql("""
                SELECT currency, bool_or(disputed) AS disputed, sum(amount) FILTER (WHERE NOT disputed) AS subtotal
                FROM (
                    SELECT m.currency, m.amount, EXISTS (
                        SELECT 1 FROM ledger_broker_decision d
                        WHERE d.operation_id = m.operation_id AND d.conflicting_component = m.component
                    ) AS disputed
                    FROM ledger_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                    WHERE o.ledger_id = :ledger AND m.cash_effect AND m.cash_date <= :asOf
                ) AS booked GROUP BY currency
                """).param("ledger", ledgerId).param("asOf", asOf).query((rs, row) -> {
                    var subtotal = rs.getBigDecimal("subtotal");
                    var known = subtotal == null ? null : subtotal.stripTrailingZeros().toPlainString();
                    var cash = rs.getBoolean("disputed") ? new CurrencyCash(CashStatus.CONFLICT, known, null)
                            : new CurrencyCash(CashStatus.CONFIRMED_FACTS_ONLY, known, known);
                    return Map.entry(rs.getString("currency"), cash);
                }).list().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        var status = currencies.values().stream().anyMatch(cash -> cash.status() == CashStatus.CONFLICT)
                ? CashStatus.CONFLICT : CashStatus.CONFIRMED_FACTS_ONLY;
        return new CashSnapshot(asOf, status, currencies);
    }

    private static Component component(String value) {
        return value == null ? null : Component.valueOf(value);
    }

    private Review withLinks(Review review) {
        var evidence = review.evidence();
        var links = jdbc.sql("SELECT id_role, external_id FROM ledger_external_link WHERE decision_id = :id")
                .param("id", evidence.decisionId()).query((rs, row) -> new ExternalRef(rs.getString(1), rs.getString(2))).list();
        return new Review(new Evidence(evidence.decisionId(), evidence.observationId(), evidence.basis(), links),
                review.status(), review.operationId(), review.decidedAt(), review.conflictingComponent());
    }

    private UUID requireBrokerJournal(long owner, UUID account) {
        return jdbc.sql("""
                SELECT s.ledger_id FROM ledger_broker_scope s JOIN account_ledger l ON l.id = s.ledger_id
                JOIN ledger_account a ON a.id = l.account_id WHERE a.id = :account AND a.owner_id = :owner
                """).param("owner", owner).param("account", account).query(UUID.class).optional()
                .orElseThrow(() -> new NoSuchElementException("Verified broker scope not found"));
    }

    private void requireObservation(UUID ledger, UUID observation) {
        if (jdbc.sql("SELECT id FROM ledger_broker_observation WHERE id = :id AND ledger_id = :ledger")
                .param("id", observation).param("ledger", ledger).query(UUID.class).optional().isEmpty()) {
            throw new NoSuchElementException("Broker observation not found on the journal");
        }
    }

    private Optional<Prior> prior(UUID ledger, UUID id, String expectedHash) {
        var result = jdbc.sql("SELECT operation_id, request_sha256 FROM ledger_broker_decision WHERE id = :id AND ledger_id = :ledger")
                .param("id", id).param("ledger", ledger).query((rs, row) -> new Prior(rs.getObject(1, UUID.class), rs.getString(2)))
                .optional();
        if (result.filter(p -> !p.hash().equals(expectedHash)).isPresent()) {
            throw new IllegalArgumentException("Local decision ID already used for different evidence or a different fact");
        }
        return result;
    }

    private void insertDecision(UUID ledger, Evidence evidence, Status status, UUID operation, String hash,
                                String applicationHash, Component target) {
        jdbc.sql("""
                INSERT INTO ledger_broker_decision (id, ledger_id, observation_id, operation_id, status, basis, request_sha256,
                    application_sha256, conflicting_component)
                VALUES (:id, :ledger, :observation, :op, :status, :basis, :sha256, :application, :target)
                """).param("id", evidence.decisionId()).param("ledger", ledger).param("observation", evidence.observationId())
                .param("op", operation).param("status", status.name()).param("basis", evidence.basis()).param("sha256", hash)
                .param("application", applicationHash).param("target", target == null ? null : target.name()).update();
        for (var link : evidence.links()) {
            jdbc.sql("""
                    INSERT INTO ledger_external_link (decision_id, observation_id, id_role, external_id)
                    VALUES (:id, :observation, :role, :externalId)
                    """).param("id", evidence.decisionId()).param("observation", evidence.observationId())
                    .param("role", link.role()).param("externalId", link.value()).update();
        }
    }

    private UUID apply(Target target, Fact fact) {
        return switch (fact) {
            case CashFact(var kind, var cash) -> switch (kind) {
                case DEPOSIT -> postings.recordDeposit(target, cash);
                case WITHDRAWAL -> postings.recordWithdrawal(target, cash);
                default -> postings.recordStandaloneCash(target, StandaloneCashKind.valueOf(kind.name()), cash);
            };
            case Dividend(var cash, var tax) -> postings.recordDividend(target, cash, tax);
            case Buy(var trade) -> postings.recordPurchase(target, trade);
            case Sell(var trade) -> postings.recordSale(target, trade);
            case Bond(var trade) -> postings.recordBondTrade(target, trade);
            case Amortization(var instrument, var date, var before, var after) ->
                    postings.recordBondAmortization(target, instrument, date, before, after);
            case Redemption(var instrument, var date, var settlement, var before, var quantity) ->
                    postings.recordBondRedemption(target, instrument, date, settlement, before, quantity);
            case Exchange(var exchange) -> postings.recordCurrencyExchange(target, exchange);
        };
    }

    private String fingerprint(Record input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
    }
}
