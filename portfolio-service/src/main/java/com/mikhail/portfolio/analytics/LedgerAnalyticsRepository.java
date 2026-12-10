package com.mikhail.portfolio.analytics;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

@Repository
public class LedgerAnalyticsRepository {
    private final JdbcClient jdbc;

    LedgerAnalyticsRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public record Account(UUID accountId, String mode) {}
    record Scope(UUID ledger, String mode) {
        boolean manual() { return "MANUAL".equals(mode); }
    }
    record Instrument(long id, String ticker, String isin, String currency) {}
    record Event(UUID operation, long instrument, String kind, LocalDate day, BigDecimal quantity,
                 BigDecimal nominalBefore, BigDecimal nominalAfter, String nominalCurrency,
                 String openingCurrency, BigDecimal openingCost, boolean adjusted, LocalDate settlement, LocalDate cashDay) {}
    record Money(UUID operation, String kind, String component, String currency, BigDecimal amount,
                 LocalDate day, boolean cashEffect, boolean disputed, boolean undated) {
        boolean confirmed() { return !disputed && !undated; }
    }
    record Facts(Scope scope, List<Instrument> instruments, List<Event> events, List<Money> money) {}

    List<Account> accounts(long owner) {
        return jdbc.sql("""
                SELECT a.id, a.mode FROM ledger_account a JOIN account_ledger l ON l.account_id = a.id
                WHERE a.owner_id = :owner ORDER BY a.mode, a.id
                """).param("owner", owner).query((r,i) -> new Account(r.getObject(1,UUID.class),r.getString(2))).list();
    }

    Facts facts(long owner, UUID account, LocalDate end) {
        var scope = jdbc.sql("""
                SELECT l.id, a.mode FROM ledger_account a JOIN account_ledger l ON l.account_id = a.id
                WHERE a.owner_id = :owner AND a.id = :account
                """).param("account", account).param("owner", owner)
                .query((r,i) -> new Scope(r.getObject(1, UUID.class), r.getString(2))).optional()
                .orElseThrow(NoSuchElementException::new);
        var money = jdbc.sql("""
                SELECT o.id, o.kind, m.component, m.currency, m.amount, m.cash_date, m.cash_effect, m.disputed, m.undated
                FROM ledger_replay_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                WHERE o.ledger_id = :ledger AND (m.cash_date <= :end OR m.undated)
                ORDER BY m.cash_date
                """).param("ledger", scope.ledger()).param("end", end).query((r,i) -> new Money(
                        r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getString(4), r.getBigDecimal(5),
                        r.getObject(6, LocalDate.class), r.getBoolean(7), r.getBoolean(8), r.getBoolean(9))).list();
        // Broker facts are monetary subtotals only; their imported history does not authorize a position replay here.
        if (!scope.manual()) return new Facts(scope, List.of(), List.of(), money);
        var events = jdbc.sql("""
                SELECT f.target_id, f.instrument_id, CASE WHEN f.component = 'OPENING' THEN 'OPENING'
                       ELSE coalesce(b.event_kind, o.kind) END AS kind,
                       f.effective_date, coalesce(a.replacement_quantity, f.quantity) AS quantity,
                       b.nominal_before, coalesce(b.nominal_after,p.nominal_amount) AS nominal_after,
                       coalesce(b.nominal_currency,p.nominal_currency) AS nominal_currency,
                       p.cost_currency, p.cost_amount, a.id IS NOT NULL AS adjusted,
                       b.settlement_date AS settlement_date, c.cash_date
                FROM ledger_position_fact f
                LEFT JOIN ledger_replay_operation o ON o.id = f.target_id
                LEFT JOIN ledger_position_opening p ON p.id = f.target_id AND f.component = 'OPENING'
                LEFT JOIN ledger_bond_event b ON b.operation_id = o.id
                LEFT JOIN ledger_cash_movement c ON c.operation_id = o.id
                LEFT JOIN ledger_active_position_adjustment a ON a.ledger_id = f.ledger_id
                    AND a.instrument_id = f.instrument_id AND a.target_id = f.target_id AND a.target_kind = f.component
                WHERE f.ledger_id = :ledger AND (f.effective_date <= :end OR c.cash_date <= :end)
                UNION ALL
                SELECT o.id, b.instrument_id, b.event_kind, b.effective_date, b.quantity_delta,
                       b.nominal_before, b.nominal_after, b.nominal_currency, NULL, NULL, false, b.settlement_date, c.cash_date
                FROM ledger_bond_event b JOIN ledger_replay_operation o ON o.id = b.operation_id
                LEFT JOIN ledger_bond_principal_cash pc ON pc.effect_id = o.id
                LEFT JOIN ledger_cash_movement c ON c.operation_id = pc.cash_operation_id
                WHERE o.ledger_id = :ledger AND (b.effective_date <= :end OR c.cash_date <= :end)
                    AND b.event_kind IN ('AMORTIZATION','REDEMPTION')
                ORDER BY 4
                """).param("ledger", scope.ledger()).param("end", end).query((r,i) -> new Event(
                        r.getObject(1, UUID.class), r.getLong(2), r.getString(3), r.getObject(4, LocalDate.class),
                        r.getBigDecimal(5), r.getBigDecimal(6), r.getBigDecimal(7), r.getString(8),
                        r.getString(9), r.getBigDecimal(10), r.getBoolean(11), r.getObject(12, LocalDate.class), r.getObject(13, LocalDate.class))).list();
        var ids = events.stream().map(Event::instrument).distinct().toList();
        var instruments = ids.isEmpty() ? List.<Instrument>of() : jdbc.sql("""
                SELECT id, ticker, isin, currency FROM securities WHERE id IN (:ids) ORDER BY id
                """).param("ids", ids).query((r,i) -> new Instrument(r.getLong(1),r.getString(2),r.getString(3),r.getString(4))).list();
        return new Facts(scope, instruments, events, money);
    }
}
