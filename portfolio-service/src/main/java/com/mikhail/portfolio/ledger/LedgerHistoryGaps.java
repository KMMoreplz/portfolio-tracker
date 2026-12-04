package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.BrokerLedgerService.GapReason;
import com.mikhail.portfolio.ledger.BrokerLedgerService.HistoryGap;
import com.mikhail.portfolio.ledger.BrokerLedgerService.ReviewScope;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Status;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Collectors;

/** Assessments affect only their proven scope; they never participate in a sum of postings. */
@Repository
class LedgerHistoryGaps {
    private static final String ACTIVE_AS_OF = """
            d.ledger_id = :ledger AND (d.gap_from IS NULL OR d.gap_from <= :day)
            AND NOT EXISTS (SELECT 1 FROM ledger_broker_decision r WHERE r.resolves_gap_id = d.id)
            """;
    private final JdbcClient jdbc;

    LedgerHistoryGaps(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<HistoryGap> position(UUID ledger, long instrument, LocalDate day) {
        return jdbc.sql("SELECT d.id, d.status FROM ledger_broker_decision d WHERE d.gap_instrument_id = :instrument AND "
                        + ACTIVE_AS_OF + " ORDER BY d.id")
                .param("ledger", ledger).param("day", day).param("instrument", instrument)
                .query((rs, row) -> summary(rs)).list();
    }

    Map<String, List<HistoryGap>> cash(UUID ledger, LocalDate day) {
        return jdbc.sql("SELECT d.id, d.status, d.gap_currency FROM ledger_broker_decision d WHERE d.gap_currency IS NOT NULL AND "
                        + ACTIVE_AS_OF + " ORDER BY d.id")
                .param("ledger", ledger).param("day", day)
                .query((rs, row) -> Map.entry(rs.getString("gap_currency"), summary(rs))).list().stream()
                .collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toUnmodifiableList())));
    }

    void requireResolutionInScope(UUID ledger, UUID assessment, UUID operation) {
        var scope = jdbc.sql("""
                SELECT gap_currency, gap_instrument_id, gap_from, candidate_operations
                FROM ledger_broker_decision WHERE id = :id AND ledger_id = :ledger
                    AND (gap_currency IS NOT NULL OR gap_instrument_id IS NOT NULL)
                """).param("id", assessment).param("ledger", ledger).query((rs, row) -> scopeOf(rs)).optional()
                .orElseThrow(() -> new NoSuchElementException("Scoped unresolved assessment not found on the journal"));
        boolean matches = scope.currency() != null ? jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                    WHERE o.ledger_id = :ledger AND o.id = :operation AND m.currency = :currency AND m.cash_effect)
                """).param("ledger", ledger).param("operation", operation).param("currency", scope.currency()).query(Boolean.class).single()
                : jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_position_fact
                    WHERE ledger_id = :ledger AND target_id = :operation AND instrument_id = :instrument)
                """).param("ledger", ledger).param("operation", operation).param("instrument", scope.instrumentId()).query(Boolean.class).single();
        if (!matches) throw new NoSuchElementException("Proven operation not found in the affected slice");
    }

    static ReviewScope scopeOf(ResultSet row) throws SQLException {
        var currency = row.getString("gap_currency");
        var instrument = row.getObject("gap_instrument_id", Long.class);
        if (currency == null && instrument == null) return null;
        var sqlArray = row.getArray("candidate_operations");
        try {
            var candidates = Arrays.stream((Object[]) sqlArray.getArray()).map(UUID.class::cast).toList();
            return new ReviewScope(currency, instrument, row.getObject("gap_from", LocalDate.class), candidates);
        } finally {
            sqlArray.free();
        }
    }

    private static HistoryGap summary(ResultSet row) throws SQLException {
        var reason = switch (Status.valueOf(row.getString("status"))) {
            case UNSUPPORTED -> GapReason.UNSUPPORTED_ACTION;
            case CONFLICT -> GapReason.AMBIGUOUS_LINK;
            case PARTIAL -> GapReason.INCOMPLETE_EVIDENCE;
            case CONFIRMED -> throw new IllegalStateException("Confirmed decision cannot be a history gap");
        };
        return new HistoryGap(row.getObject("id", UUID.class), reason);
    }
}
