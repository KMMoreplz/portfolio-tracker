package com.mikhail.portfolio.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.zone.ZoneRulesProvider;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
class LedgerReplayRepository {
    private final JdbcClient jdbc;

    LedgerReplayRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Trade(String kind, long instrument) {}
    record Revision(UUID id, UUID previous, UUID replacement, String reason, long author, OffsetDateTime recordedAt) {}

    Optional<Trade> original(UUID ledger, UUID operation) {
        return jdbc.sql("""
                SELECT o.kind, m.instrument_id FROM ledger_operation o
                JOIN ledger_instrument_movement m ON m.operation_id = o.id
                WHERE o.ledger_id = :ledger AND o.id = :operation AND o.source = 'MANUAL' AND o.kind IN ('BUY', 'SELL')
                    AND NOT EXISTS (SELECT 1 FROM ledger_manual_operation_revision r WHERE r.replacement_id = o.id)
                """).param("ledger", ledger).param("operation", operation)
                .query((rs, row) -> new Trade(rs.getString("kind"), rs.getLong("instrument_id"))).optional();
    }

    List<Revision> revisions(UUID ledger, UUID root) {
        return jdbc.sql("""
                WITH RECURSIVE chain AS (
                    SELECT r.*, 1 AS depth FROM ledger_manual_operation_revision r
                        WHERE ledger_id = :ledger AND root_id = :root AND previous_id = :root
                    UNION ALL
                    SELECT r.*, c.depth + 1 FROM ledger_manual_operation_revision r
                        JOIN chain c ON r.previous_id = c.replacement_id
                        WHERE r.ledger_id = :ledger AND r.root_id = :root
                ) SELECT * FROM chain ORDER BY depth
                """).param("ledger", ledger).param("root", root).query(LedgerReplayRepository::revision).list();
    }

    boolean adjusted(UUID ledger, UUID operation) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_active_position_adjustment
                    WHERE ledger_id = :ledger AND target_id = :operation AND target_kind = 'INSTRUMENT')
                """).param("ledger", ledger).param("operation", operation).query(Boolean.class).single();
    }

    boolean sameReplacement(UUID operation, LedgerReplayService.Replacement candidate) {
        if (operation == null || candidate == null) return operation == null && candidate == null;
        var fee = candidate.fee();
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_instrument_movement m JOIN ledger_cash_movement c USING (operation_id)
                    LEFT JOIN ledger_fee f USING (operation_id) WHERE m.operation_id = :operation
                    AND abs(m.quantity) = :quantity AND m.unit_price = :price AND m.price_currency = :priceCurrency
                    AND m.trade_date = :day AND c.currency = :currency AND c.amount = :cash AND c.cash_date = :cashDay
                    AND f.currency IS NOT DISTINCT FROM :feeCurrency AND f.amount IS NOT DISTINCT FROM :fee
                    AND f.cash_date IS NOT DISTINCT FROM :feeDay AND f.treatment IS NOT DISTINCT FROM :treatment)
                """).param("operation", operation).param("quantity", candidate.quantity()).param("price", candidate.unitPrice())
                .param("priceCurrency", candidate.priceCurrency()).param("day", candidate.tradeDate())
                .param("currency", candidate.cash().currency()).param("cash", candidate.cash().amount())
                .param("cashDay", candidate.cash().date()).param("feeCurrency", fee == null ? null : fee.cash().currency())
                .param("fee", fee == null ? null : fee.cash().amount()).param("feeDay", fee == null ? null : fee.cash().date())
                .param("treatment", fee == null ? null : fee.treatment().name()).query(Boolean.class).single();
    }

    void append(UUID ledger, UUID root, UUID previous, UUID replacement, UUID command, long author, String reason) {
        jdbc.sql("""
                INSERT INTO ledger_manual_operation_revision (id, ledger_id, root_id, previous_id, replacement_id, recorded_by, reason)
                VALUES (:id, :ledger, :root, :previous, :replacement, :author, :reason)
                """).param("id", command).param("ledger", ledger).param("root", root).param("previous", previous)
                .param("replacement", replacement).param("author", author).param("reason", reason).update();
    }

    void insertTime(UUID operation, BrokerLedgerService.Component component, LedgerEffectTime time) {
        jdbc.sql("""
                INSERT INTO ledger_effect_time (operation_id, component, time_role, granularity, original_text, comparison_clock, basis,
                    effect_day, zone_rules_version) VALUES (:op, :component, :role, :granularity, :original, :clock, :basis, :day, :rules)
                """).param("op", operation).param("component", component.name()).param("role", time.role().name())
                .param("granularity", time.granularity().name()).param("original", time.original()).param("clock", time.clock())
                .param("basis", time.basis()).param("day", time.day(), java.sql.Types.DATE)
                .param("rules", time.reportDayProved() ? ZoneRulesProvider.getVersions(LedgerEffectTime.REPORT_ZONE.getId()).lastKey() : null).update();
    }

    Map<BrokerLedgerService.Component, BrokerLedgerService.DatedEvidence> times(UUID operation) {
        var dates = new EnumMap<BrokerLedgerService.Component, BrokerLedgerService.DatedEvidence>(BrokerLedgerService.Component.class);
        jdbc.sql("""
                SELECT component, time_role, granularity, original_text, comparison_clock, basis, effect_day, report_zone, zone_rules_version
                FROM ledger_effect_time WHERE operation_id = :op
                """).param("op", operation).query((rs, row) -> Map.entry(BrokerLedgerService.Component.valueOf(rs.getString("component")),
                        new BrokerLedgerService.DatedEvidence(new LedgerEffectTime(LedgerEffectTime.Role.valueOf(rs.getString("time_role")),
                                LedgerEffectTime.Granularity.valueOf(rs.getString("granularity")), rs.getString("original_text"),
                                rs.getString("comparison_clock"), rs.getString("basis"), rs.getObject("effect_day") != null),
                                rs.getObject("effect_day", LocalDate.class), rs.getString("report_zone"), rs.getString("zone_rules_version"))))
                .list().forEach(entry -> dates.put(entry.getKey(), entry.getValue()));
        return dates;
    }

    boolean canCancel(UUID journal, UUID operation, UUID observation, BrokerLedgerService.Component component, UUID expectedOrigin) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_operation o JOIN ledger_broker_observation s ON s.ledger_id = o.ledger_id
                    WHERE o.ledger_id = :journal AND o.id = :operation AND o.source = 'BROKER'
                        AND s.id = :observation AND btrim(s.source_status) <> ''
                        AND EXISTS (SELECT 1 FROM ledger_component_origin p WHERE p.operation_id = o.id)
                        AND NOT EXISTS (SELECT 1 FROM ledger_component_origin p WHERE p.operation_id = o.id AND p.observation_id = s.id)
                        AND (:component::text IS NULL OR EXISTS (SELECT 1 FROM ledger_component_origin p
                            WHERE p.operation_id = o.id AND p.component = :component AND p.observation_id = :expected
                            AND (:component <> 'CASH' OR o.kind <> 'BOND_PRINCIPAL_CREDIT'))))
                """).param("journal", journal).param("operation", operation).param("observation", observation)
                .param("component", component == null ? null : component.name()).param("expected", expectedOrigin).query(Boolean.class).single();
    }

    boolean matchingOrder(UUID operation, UUID observation) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_observation_external_ref n JOIN ledger_external_link old USING (id_role, external_id)
                    JOIN ledger_broker_decision d ON d.id = old.decision_id
                    WHERE n.observation_id = :observation AND n.id_role = 'ORDER'
                        AND d.operation_id = :operation AND d.application_sha256 IS NOT NULL)
                """).param("operation", operation).param("observation", observation).query(Boolean.class).single();
    }

    void insertCancellation(UUID decision, UUID operation, BrokerLedgerService.Component component, UUID expectedOrigin) {
        jdbc.sql("""
                INSERT INTO ledger_broker_cancellation (decision_id, operation_id, component, target_observation_id)
                VALUES (:decision, :operation, :component, :origin)
                """).param("decision", decision).param("operation", operation)
                .param("component", component == null ? null : component.name()).param("origin", expectedOrigin).update();
    }

    List<BrokerLedgerService.BrokerCancellation> cancellations(UUID operation) {
        return jdbc.sql("""
                SELECT d.id, d.observation_id, d.basis, d.decided_at, c.component, c.target_observation_id
                FROM ledger_broker_cancellation c JOIN ledger_broker_decision d ON d.id = c.decision_id
                WHERE c.operation_id = :op ORDER BY d.decided_at, d.id
                """).param("op", operation).query((rs, row) -> {
            var value = rs.getString("component");
            return new BrokerLedgerService.BrokerCancellation(rs.getObject("id", UUID.class), rs.getObject("observation_id", UUID.class),
                    value == null ? BrokerLedgerService.CancellationScope.ORDER_REMAINDER : BrokerLedgerService.CancellationScope.CONFIRMED_COMPONENT,
                    value == null ? null : BrokerLedgerService.Component.valueOf(value), rs.getObject("target_observation_id", UUID.class),
                    rs.getString("basis"), rs.getObject("decided_at", OffsetDateTime.class));
        }).list();
    }

    private static Revision revision(ResultSet rs, int row) throws SQLException {
        return new Revision(rs.getObject("id", UUID.class), rs.getObject("previous_id", UUID.class),
                rs.getObject("replacement_id", UUID.class), rs.getString("reason"), rs.getLong("recorded_by"),
                rs.getObject("recorded_at", OffsetDateTime.class));
    }
}
