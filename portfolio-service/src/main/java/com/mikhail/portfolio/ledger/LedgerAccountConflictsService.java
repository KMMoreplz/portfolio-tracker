package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;

/** Чтение и разрешение конфликтов/неопределённостей брокерского журнала без изменения исходных наблюдений и фактов. */
@Service
public class LedgerAccountConflictsService {
    private final JdbcClient jdbc;
    private final LedgerAnalyticsRepository analytics;
    private final BrokerLedgerService brokerLedger;
    private final BrokerLedgerObservationStore observations;

    public LedgerAccountConflictsService(JdbcClient jdbc,
                                         LedgerAnalyticsRepository analytics,
                                         BrokerLedgerService brokerLedger,
                                         BrokerLedgerObservationStore observations) {
        this.jdbc = jdbc;
        this.analytics = analytics;
        this.brokerLedger = brokerLedger;
        this.observations = observations;
    }

    public static final class ConflictAlreadyResolvedException extends RuntimeException {
        public ConflictAlreadyResolvedException(String message) {
            super(message);
        }
    }

    public record ObservationBrief(UUID id, String externalAccountRef, String method, String sourceStatus,
                                   String sourceTimeText, OffsetDateTime receivedAt,
                                   String originalPaymentCurrency, String originalPaymentText,
                                   List<ExternalRef> externalRefs) {}

    public record CandidateSummary(UUID operationId, String kind, String source, LocalDate effectiveDate,
                                   String ticker, String currency, String cashAmount, String quantity) {}

    public record ResolutionSummary(UUID decisionId, UUID observationId, UUID operationId, String basis,
                                    OffsetDateTime decidedAt) {}

    public record DecisionConflict(UUID decisionId, String status, boolean resolved, boolean resolvable,
                                   String basis, OffsetDateTime decidedAt, String conflictingComponent,
                                   UUID operationId, String gapCurrency, Long gapInstrumentId,
                                   String gapTicker, LocalDate gapFrom, String affectedSummary,
                                   ObservationBrief observation, List<CandidateSummary> candidates,
                                   ResolutionSummary resolution) {}

    public record ImportConflictItem(UUID runId, String digest, String summary) {}

    public record ConflictsView(UUID accountId, String mode, int openCount,
                                List<DecisionConflict> decisions, List<ImportConflictItem> importConflicts) {}

    public record ResolveCommand(UUID operationId, String basis, UUID observationId) {}

    public record ResolveResult(UUID resolutionDecisionId, UUID resolvedConflictId,
                                UUID operationId, String status) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ConflictsView list(long ownerId, UUID accountId) {
        var scope = analytics.scope(ownerId, accountId);
        var decisions = loadDecisionConflicts(scope.ledger());
        var importConflicts = loadLatestImportConflicts(accountId);
        int openDecisions = (int) decisions.stream().filter(d -> !d.resolved()).count();
        return new ConflictsView(accountId, scope.mode(), openDecisions + importConflicts.size(), decisions, importConflicts);
    }

    public int openCount(long ownerId, UUID accountId) {
        var scope = analytics.scope(ownerId, accountId);
        int openDecisions = jdbc.sql("""
                SELECT count(*)
                FROM ledger_broker_decision d
                WHERE d.ledger_id = :ledger
                  AND d.status IN ('PARTIAL', 'CONFLICT', 'UNSUPPORTED')
                  AND NOT EXISTS (SELECT 1 FROM ledger_broker_decision r WHERE r.resolves_gap_id = d.id)
                  AND NOT EXISTS (
                      SELECT 1 FROM ledger_broker_decision newer
                      WHERE newer.ledger_id = d.ledger_id AND newer.observation_id = d.observation_id
                        AND newer.status = 'CONFIRMED' AND (newer.decided_at, newer.id) > (d.decided_at, d.id)
                  )
                """).param("ledger", scope.ledger()).query(Integer.class).single();
        return openDecisions + loadLatestImportConflicts(accountId).size();
    }

    @Transactional
    public ResolveResult resolve(long ownerId, UUID accountId, UUID decisionId, ResolveCommand cmd) {
        var scope = analytics.scope(ownerId, accountId);
        var row = jdbc.sql("""
                SELECT d.id, d.observation_id, d.status, d.gap_currency, d.gap_instrument_id,
                    res.id AS resolved_by_id
                FROM ledger_broker_decision d
                LEFT JOIN ledger_broker_decision res ON res.resolves_gap_id = d.id
                WHERE d.ledger_id = :ledger AND d.id = :decision
                  AND d.status IN ('PARTIAL', 'CONFLICT', 'UNSUPPORTED')
                """).param("ledger", scope.ledger()).param("decision", decisionId)
                .query((rs, i) -> new ConflictTarget(
                        rs.getObject("id", UUID.class),
                        rs.getObject("observation_id", UUID.class),
                        rs.getString("status"),
                        rs.getString("gap_currency"),
                        rs.getObject("gap_instrument_id", Long.class),
                        rs.getObject("resolved_by_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new NoSuchElementException("Conflict decision not found on account"));

        if (row.resolvedById() != null) {
            throw new ConflictAlreadyResolvedException("Конфликт уже разрешён ранее");
        }
        if (row.gapCurrency() == null && row.gapInstrumentId() == null) {
            throw new IllegalArgumentException(
                    "Конфликт принятого компонента не закрывается сопоставлением операции; требуется корректировка или повторная сверка");
        }
        if (cmd == null || cmd.operationId() == null || cmd.basis() == null || cmd.basis().isBlank()) {
            throw new IllegalArgumentException("Для разрешения конфликта укажите операцию и подтверждающее основание");
        }
        UUID effectiveObsId = cmd.observationId() != null ? cmd.observationId() : row.observationId();
        var obsRefs = observations.find(ownerId, accountId, effectiveObsId)
                .map(o -> List.copyOf(o.input().refs()))
                .orElseThrow(() -> new NoSuchElementException("Broker observation not found on the journal"));

        UUID resolutionId = UUID.randomUUID();
        var evidence = new BrokerLedgerService.Evidence(resolutionId, effectiveObsId, cmd.basis().trim(), obsRefs);
        brokerLedger.resolveUncertainty(ownerId, accountId, evidence, cmd.operationId(), decisionId);
        return new ResolveResult(resolutionId, decisionId, cmd.operationId(), BrokerLedgerService.Status.CONFIRMED.name());
    }

    private List<DecisionConflict> loadDecisionConflicts(UUID ledgerId) {
        var rows = jdbc.sql("""
                SELECT d.id, d.status, d.basis, d.decided_at, d.conflicting_component, d.operation_id,
                    d.gap_currency, d.gap_instrument_id, gs.ticker AS gap_ticker, d.gap_from, d.candidate_operations,
                    ob.id AS obs_id, ob.external_account_ref, ob.source_method, ob.source_status, ob.source_time_text,
                    ob.received_at, ob.original_payment_currency, ob.original_payment_text,
                    res.id AS res_id, res.observation_id AS res_obs_id, res.operation_id AS res_op_id,
                    res.basis AS res_basis, res.decided_at AS res_decided_at
                FROM ledger_broker_decision d
                JOIN ledger_broker_observation ob ON ob.id = d.observation_id
                LEFT JOIN securities gs ON gs.id = d.gap_instrument_id
                LEFT JOIN ledger_broker_decision res ON res.resolves_gap_id = d.id
                WHERE d.ledger_id = :ledger AND d.status IN ('PARTIAL', 'CONFLICT', 'UNSUPPORTED')
                ORDER BY (res.id IS NULL) DESC, d.decided_at DESC, d.id DESC
                """).param("ledger", ledgerId).query((rs, i) -> {
                    UUID obsId = rs.getObject("obs_id", UUID.class);
                    var refs = jdbc.sql("""
                            SELECT id_role, external_id FROM ledger_observation_external_ref
                            WHERE observation_id = :obs ORDER BY id_role, external_id
                            """).param("obs", obsId).query((r, j) -> new ExternalRef(r.getString(1), r.getString(2))).list();
                    var obs = new ObservationBrief(obsId, rs.getString("external_account_ref"), rs.getString("source_method"),
                            rs.getString("source_status"), rs.getString("source_time_text"),
                            rs.getObject("received_at", OffsetDateTime.class),
                            rs.getString("original_payment_currency"), rs.getString("original_payment_text"), refs);
                    UUID resId = rs.getObject("res_id", UUID.class);
                    var resolution = resId == null ? null : new ResolutionSummary(
                            resId, rs.getObject("res_obs_id", UUID.class), rs.getObject("res_op_id", UUID.class),
                            rs.getString("res_basis"), rs.getObject("res_decided_at", OffsetDateTime.class));
                    List<UUID> candidateIds = readUuids(rs.getArray("candidate_operations"));
                    Long gapInstId = rs.getObject("gap_instrument_id", Long.class);
                    String gapCurrency = rs.getString("gap_currency");
                    String gapTicker = rs.getString("gap_ticker");
                    LocalDate gapFrom = rs.getObject("gap_from", LocalDate.class);
                    UUID opId = rs.getObject("operation_id", UUID.class);
                    String conflictComp = rs.getString("conflicting_component");
                    boolean resolvable = gapCurrency != null || gapInstId != null;
                    return new RawConflict(rs.getObject("id", UUID.class), rs.getString("status"),
                            resId != null, resolvable, rs.getString("basis"),
                            rs.getObject("decided_at", OffsetDateTime.class), conflictComp, opId,
                            gapCurrency, gapInstId, gapTicker, gapFrom, obs, candidateIds, resolution);
                }).list();

        return rows.stream().map(r -> {
            List<CandidateSummary> candidates = r.resolvable()
                    ? loadCandidates(ledgerId, r.candidateIds(), r.gapCurrency(), r.gapInstrumentId())
                    : List.of();
            String affected = describeAffected(r);
            return new DecisionConflict(r.id(), r.status(), r.resolved(), r.resolvable(), r.basis(),
                    r.decidedAt(), r.conflictingComponent(), r.operationId(), r.gapCurrency(), r.gapInstrumentId(),
                    r.gapTicker(), r.gapFrom(), affected, r.observation(), candidates, r.resolution());
        }).toList();
    }

    private List<CandidateSummary> loadCandidates(UUID ledgerId, List<UUID> explicitIds,
                                                  String gapCurrency, Long gapInstrumentId) {
        Map<UUID, CandidateSummary> byId = new LinkedHashMap<>();
        if (!explicitIds.isEmpty()) {
            jdbc.sql("""
                    SELECT o.id, o.kind, o.source,
                        COALESCE(im.trade_date, cm.cash_date, be.effective_date) AS effective_date,
                        s.ticker, COALESCE(cm.currency, im.price_currency) AS currency,
                        cm.amount::text AS cash_amount, COALESCE(im.quantity, be.quantity_delta)::text AS quantity
                    FROM ledger_operation o
                    LEFT JOIN ledger_cash_movement cm ON cm.operation_id = o.id
                    LEFT JOIN ledger_instrument_movement im ON im.operation_id = o.id
                    LEFT JOIN ledger_bond_event be ON be.operation_id = o.id
                    LEFT JOIN ledger_payout_instrument pi ON pi.operation_id = o.id
                    LEFT JOIN securities s ON s.id = COALESCE(im.instrument_id, be.instrument_id, pi.instrument_id)
                    WHERE o.ledger_id = :ledger AND o.id IN (:ids)
                    ORDER BY effective_date DESC NULLS LAST, o.recorded_at DESC
                    """).param("ledger", ledgerId).param("ids", explicitIds)
                    .query((rs, i) -> new CandidateSummary(
                            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("source"),
                            rs.getObject("effective_date", LocalDate.class), rs.getString("ticker"),
                            rs.getString("currency"), rs.getString("cash_amount"), rs.getString("quantity")))
                    .list().forEach(c -> byId.put(c.operationId(), c));
        }
        if (byId.isEmpty() && gapInstrumentId != null) {
            jdbc.sql("""
                    SELECT o.id, o.kind, o.source, f.effective_date, s.ticker,
                        COALESCE(cm.currency, im.price_currency) AS currency,
                        cm.amount::text AS cash_amount, f.quantity::text AS quantity
                    FROM ledger_position_fact f
                    JOIN ledger_operation o ON o.id = f.target_id
                    LEFT JOIN ledger_cash_movement cm ON cm.operation_id = o.id
                    LEFT JOIN ledger_instrument_movement im ON im.operation_id = o.id
                    JOIN securities s ON s.id = f.instrument_id
                    WHERE f.ledger_id = :ledger AND f.instrument_id = :inst
                    ORDER BY f.effective_date DESC, o.recorded_at DESC
                    LIMIT 25
                    """).param("ledger", ledgerId).param("inst", gapInstrumentId)
                    .query((rs, i) -> new CandidateSummary(
                            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("source"),
                            rs.getObject("effective_date", LocalDate.class), rs.getString("ticker"),
                            rs.getString("currency"), rs.getString("cash_amount"), rs.getString("quantity")))
                    .list().forEach(c -> byId.put(c.operationId(), c));
        } else if (byId.isEmpty() && gapCurrency != null) {
            jdbc.sql("""
                    SELECT o.id, o.kind, o.source, m.cash_date AS effective_date,
                        s.ticker, m.currency, m.amount::text AS cash_amount, NULL::text AS quantity
                    FROM ledger_monetary_component m
                    JOIN ledger_operation o ON o.id = m.operation_id
                    LEFT JOIN ledger_instrument_movement im ON im.operation_id = o.id
                    LEFT JOIN ledger_bond_event be ON be.operation_id = o.id
                    LEFT JOIN ledger_payout_instrument pi ON pi.operation_id = o.id
                    LEFT JOIN securities s ON s.id = COALESCE(im.instrument_id, be.instrument_id, pi.instrument_id)
                    WHERE o.ledger_id = :ledger AND m.currency = :currency AND m.cash_effect
                    ORDER BY m.cash_date DESC, o.recorded_at DESC
                    LIMIT 25
                    """).param("ledger", ledgerId).param("currency", gapCurrency)
                    .query((rs, i) -> new CandidateSummary(
                            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("source"),
                            rs.getObject("effective_date", LocalDate.class), rs.getString("ticker"),
                            rs.getString("currency"), rs.getString("cash_amount"), rs.getString("quantity")))
                    .list().forEach(c -> byId.put(c.operationId(), c));
        }
        return List.copyOf(byId.values());
    }

    private List<ImportConflictItem> loadLatestImportConflicts(UUID accountId) {
        return jdbc.sql("""
                SELECT c.run_id, c.digest, c.payload
                FROM broker_import_conflict c
                JOIN broker_import_run r ON r.run_id = c.run_id
                WHERE r.account_id = :account
                  AND r.generation = (SELECT max(generation) FROM broker_import_run WHERE account_id = :account)
                ORDER BY c.digest
                """).param("account", accountId)
                .query((rs, i) -> new ImportConflictItem(
                        rs.getObject("run_id", UUID.class),
                        rs.getString("digest"),
                        summarizePayload(rs.getString("payload"))))
                .list();
    }

    private static String summarizePayload(String payload) {
        if (payload == null || payload.isBlank()) return "Конфликт импорта без текста";
        String compact = payload.replaceAll("[\\r\\n]+", " ").trim();
        return compact.length() > 240 ? compact.substring(0, 240) + "..." : compact;
    }

    private static String describeAffected(RawConflict r) {
        StringBuilder sb = new StringBuilder();
        if (r.gapInstrumentId() != null) {
            sb.append("Затронута позиция по инструменту ")
                    .append(r.gapTicker() != null ? r.gapTicker() : "#" + r.gapInstrumentId());
        } else if (r.gapCurrency() != null) {
            sb.append("Затронут денежный остаток в валюте ").append(r.gapCurrency());
        } else if (r.operationId() != null) {
            sb.append("Спорный компонент ").append(Objects.toString(r.conflictingComponent(), "UNKNOWN"))
                    .append(" операции ").append(r.operationId());
        } else {
            sb.append("Оценка полноты истории счёта");
        }
        if (r.gapFrom() != null) sb.append(" с даты ").append(r.gapFrom());
        sb.append(" (аналитика/ребалансировка ограничены до подтверждения)");
        return sb.toString();
    }

    private static List<UUID> readUuids(Array array) throws SQLException {
        if (array == null) return List.of();
        try {
            return Arrays.stream((Object[]) array.getArray()).map(UUID.class::cast).toList();
        } finally {
            array.free();
        }
    }

    private record ConflictTarget(UUID id, UUID observationId, String status, String gapCurrency,
                                 Long gapInstrumentId, UUID resolvedById) {}

    private record RawConflict(UUID id, String status, boolean resolved, boolean resolvable, String basis,
                               OffsetDateTime decidedAt, String conflictingComponent, UUID operationId,
                               String gapCurrency, Long gapInstrumentId, String gapTicker, LocalDate gapFrom,
                               ObservationBrief observation, List<UUID> candidateIds, ResolutionSummary resolution) {}
}
