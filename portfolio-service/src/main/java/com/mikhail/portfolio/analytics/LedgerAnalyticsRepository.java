package com.mikhail.portfolio.analytics;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

@Repository
public class LedgerAnalyticsRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    LedgerAnalyticsRepository(JdbcClient jdbc) {
        this(jdbc, null);
    }

    @Autowired
    LedgerAnalyticsRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    public record Account(UUID accountId, String mode) {}
    public record Scope(UUID ledger, String mode) {
        public boolean manual() { return "MANUAL".equals(mode); }
    }
    public record Instrument(long id, String ticker, String isin, String currency, String name) {
        public Instrument(long id, String ticker, String isin, String currency) {
            this(id, ticker, isin, currency, null);
        }
    }
    public record Event(UUID operation, long instrument, String kind, LocalDate day, BigDecimal quantity,
                        BigDecimal nominalBefore, BigDecimal nominalAfter, String nominalCurrency,
                        String openingCurrency, BigDecimal openingCost, boolean adjusted, LocalDate settlement,
                        LocalDate cashDay, UUID principalCashOperation) {
        Event(UUID operation, long instrument, String kind, LocalDate day, BigDecimal quantity,
              BigDecimal nominalBefore, BigDecimal nominalAfter, String nominalCurrency,
              String openingCurrency, BigDecimal openingCost, boolean adjusted, LocalDate settlement, LocalDate cashDay) {
            this(operation, instrument, kind, day, quantity, nominalBefore, nominalAfter, nominalCurrency,
                    openingCurrency, openingCost, adjusted, settlement, cashDay, null);
        }
    }
    public record Money(UUID operation, String kind, String component, String currency, BigDecimal amount,
                        LocalDate day, boolean cashEffect, boolean disputed, boolean undated, Long instrumentId) {
        Money(UUID operation, String kind, String component, String currency, BigDecimal amount,
              LocalDate day, boolean cashEffect, boolean disputed, boolean undated) {
            this(operation, kind, component, currency, amount, day, cashEffect, disputed, undated, null);
        }
        public boolean confirmed() { return !disputed && !undated; }
    }
    public record Facts(Scope scope, List<Instrument> instruments, List<Event> events, List<Money> money) {}

    record CachedSlice(LocalDate valuationDate, long revision, BigDecimal totalRub, BigDecimal securitiesRub,
                       String reason, String stateJson) {}

    record HistoryCacheRead(Scope scope, long stateRevision, long factSignature, LocalDate firstFactDay,
                            Map<LocalDate, CachedSlice> slicesInRange, CachedSlice checkpointBefore) {}

    List<Account> accounts(long owner) {
        return jdbc.sql("""
                SELECT a.id, a.mode FROM ledger_account a JOIN account_ledger l ON l.account_id = a.id
                WHERE a.owner_id = :owner ORDER BY a.mode, a.id
                """).param("owner", owner).query((r,i) -> new Account(r.getObject(1,UUID.class),r.getString(2))).list();
    }

    public Scope scope(long owner, UUID account) {
        return jdbc.sql("""
                SELECT l.id, a.mode FROM ledger_account a JOIN account_ledger l ON l.account_id = a.id
                WHERE a.owner_id = :owner AND a.id = :account
                """).param("account", account).param("owner", owner)
                .query((r, i) -> new Scope(r.getObject(1, UUID.class), r.getString(2))).optional()
                .orElseThrow(NoSuchElementException::new);
    }

    long factSignature(UUID ledgerId) {
        return jdbc.sql("""
                SELECT (SELECT count(*) FROM ledger_operation WHERE ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_position_opening WHERE ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_position_adjustment WHERE ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_position_adjustment_cancellation c
                        JOIN ledger_position_adjustment a ON a.id = c.adjustment_id WHERE a.ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_manual_operation_revision WHERE ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_effect_time t
                        JOIN ledger_operation o ON o.id = t.operation_id WHERE o.ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_broker_cancellation c
                        JOIN ledger_operation o ON o.id = c.operation_id WHERE o.ledger_id = :ledger)
                     + (SELECT count(*) FROM ledger_broker_decision WHERE ledger_id = :ledger)
                """).param("ledger", ledgerId).query(Long.class).single();
    }

    HistoryCacheRead loadHistoryCache(long owner, UUID account, LocalDate from, LocalDate through) {
        var sc = scope(owner, account);
        long rev = jdbc.sql("SELECT revision FROM ledger_valuation_state WHERE ledger_id = :ledger")
                .param("ledger", sc.ledger()).query(Long.class).optional().orElse(0L);
        long sig = factSignature(sc.ledger());
        LocalDate firstDay = jdbc.sql("""
                SELECT min(day) FROM (
                    SELECT min(m.cash_date) AS day
                    FROM ledger_replay_monetary_component m
                    JOIN ledger_operation o ON o.id = m.operation_id
                    WHERE o.ledger_id = :ledger AND NOT m.disputed AND NOT m.undated AND m.cash_date <= :end
                    UNION ALL
                    SELECT min(f.effective_date)
                    FROM ledger_position_fact f
                    LEFT JOIN ledger_cash_movement c ON c.operation_id = f.target_id
                    WHERE f.ledger_id = :ledger AND (f.effective_date <= :end OR c.cash_date <= :end)
                    UNION ALL
                    SELECT min(b.effective_date)
                    FROM ledger_bond_event b JOIN ledger_replay_operation o ON o.id = b.operation_id
                    LEFT JOIN ledger_bond_principal_cash pc ON pc.effect_id = o.id
                    LEFT JOIN ledger_cash_movement c ON c.operation_id = pc.cash_operation_id
                    WHERE o.ledger_id = :ledger AND (b.effective_date <= :end OR c.cash_date <= :end)
                      AND b.event_kind IN ('AMORTIZATION', 'REDEMPTION')
                ) days
                """).param("ledger", sc.ledger()).param("end", through).query(LocalDate.class).optional().orElse(null);

        var slices = new LinkedHashMap<LocalDate, CachedSlice>();
        if (rev > 0) {
            jdbc.sql("""
                    SELECT valuation_date, ledger_revision, total_rub, securities_rub, reason, state_json
                    FROM ledger_valuation_slice
                    WHERE ledger_id = :ledger AND valuation_date BETWEEN :from AND :through
                    ORDER BY valuation_date
                    """).param("ledger", sc.ledger()).param("from", from).param("through", through)
                    .query((r, i) -> new CachedSlice(
                            r.getObject(1, LocalDate.class), r.getLong(2), r.getBigDecimal(3),
                            r.getBigDecimal(4), r.getString(5), r.getString(6)))
                    .list().forEach(s -> slices.put(s.valuationDate(), s));
        }
        CachedSlice checkpointBefore = rev == 0 ? null : jdbc.sql("""
                SELECT valuation_date, ledger_revision, total_rub, securities_rub, reason, state_json
                FROM ledger_valuation_slice
                WHERE ledger_id = :ledger AND valuation_date < :from AND state_json IS NOT NULL
                ORDER BY valuation_date DESC
                LIMIT 1
                """).param("ledger", sc.ledger()).param("from", from)
                .query((r, i) -> new CachedSlice(
                        r.getObject(1, LocalDate.class), r.getLong(2), r.getBigDecimal(3),
                        r.getBigDecimal(4), r.getString(5), r.getString(6)))
                .optional().orElse(null);

        return new HistoryCacheRead(sc, rev, sig, firstDay, slices, checkpointBefore);
    }

    Map<LocalDate, CachedSlice> cachedSlices(UUID ledgerId, Collection<LocalDate> dates) {
        var map = new LinkedHashMap<LocalDate, CachedSlice>();
        if (dates.isEmpty()) return map;
        jdbc.sql("""
                SELECT valuation_date, ledger_revision, total_rub, securities_rub, reason, state_json
                FROM ledger_valuation_slice
                WHERE ledger_id = :ledger AND valuation_date IN (:dates)
                """).param("ledger", ledgerId).param("dates", dates)
                .query((r, i) -> new CachedSlice(
                        r.getObject(1, LocalDate.class), r.getLong(2), r.getBigDecimal(3),
                        r.getBigDecimal(4), r.getString(5), r.getString(6)))
                .list().forEach(s -> map.put(s.valuationDate(), s));
        return map;
    }

    void saveSlicesIfRevisionMatches(UUID ledgerId, long expectedRevision, long expectedFactSignature, List<CachedSlice> slices) {
        if (slices.isEmpty() || batch == null) return;
        jdbc.sql("INSERT INTO ledger_valuation_state (ledger_id, revision) VALUES (:ledger, 1) ON CONFLICT DO NOTHING")
                .param("ledger", ledgerId).update();
        long currentRev = jdbc.sql("SELECT revision FROM ledger_valuation_state WHERE ledger_id = :ledger FOR UPDATE")
                .param("ledger", ledgerId).query(Long.class).single();
        if (expectedRevision > 0) {
            if (currentRev != expectedRevision) return;
        } else {
            if (currentRev != 1L || factSignature(ledgerId) != expectedFactSignature) return;
        }
        batch.batchUpdate("""
                INSERT INTO ledger_valuation_slice (
                    ledger_id, valuation_date, ledger_revision, total_rub, securities_rub, reason, state_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (ledger_id, valuation_date) DO UPDATE SET
                    ledger_revision = EXCLUDED.ledger_revision,
                    total_rub = EXCLUDED.total_rub,
                    securities_rub = EXCLUDED.securities_rub,
                    reason = EXCLUDED.reason,
                    state_json = EXCLUDED.state_json,
                    computed_at = now()
                """, slices, 250, (ps, slice) -> {
            ps.setObject(1, ledgerId);
            ps.setDate(2, Date.valueOf(slice.valuationDate()));
            ps.setLong(3, currentRev);
            ps.setObject(4, slice.totalRub(), Types.NUMERIC);
            ps.setObject(5, slice.securitiesRub(), Types.NUMERIC);
            ps.setObject(6, slice.reason(), Types.VARCHAR);
            ps.setObject(7, slice.stateJson(), Types.VARCHAR);
        });
    }

    void invalidateAll(long owner, UUID account) {
        var sc = scope(owner, account);
        jdbc.sql("""
                INSERT INTO ledger_valuation_state (ledger_id, revision) VALUES (:ledger, 1)
                ON CONFLICT (ledger_id) DO UPDATE SET revision = ledger_valuation_state.revision + 1
                """).param("ledger", sc.ledger()).update();
        jdbc.sql("DELETE FROM ledger_valuation_slice WHERE ledger_id = :ledger")
                .param("ledger", sc.ledger()).update();
    }

    Facts facts(long owner, UUID account, LocalDate end) {
        return facts(scope(owner, account), null, end, Set.of(), false);
    }

    /**
     * Загружает факты позиций и денег для оценки ребалансировки. Для не-manual счёта вызывается
     * только после независимого подтверждения завершённости и сверки импорта.
     */
    public Facts factsForValuation(Scope scope, LocalDate end) {
        return facts(scope, null, end, Set.of(), true);
    }

    Facts factsAfter(Scope sc, LocalDate afterDate, LocalDate end, Set<Long> extraInstrumentIds) {
        return facts(sc, afterDate, end, extraInstrumentIds, false);
    }

    private Facts facts(Scope scope, LocalDate afterDate, LocalDate end, Set<Long> extraInstrumentIds,
                        boolean includeReconciledNonManual) {
        String moneySql = afterDate == null ? """
                SELECT o.id, o.kind, m.component, m.currency, m.amount, m.cash_date, m.cash_effect, m.disputed, m.undated,
                       ci.instrument_id
                FROM ledger_replay_monetary_component m
                JOIN ledger_operation o ON o.id = m.operation_id
                LEFT JOIN ledger_payout_instrument ci ON ci.operation_id = o.id
                WHERE o.ledger_id = :ledger AND (m.cash_date <= :end OR m.undated)
                ORDER BY m.cash_date
                """ : """
                SELECT o.id, o.kind, m.component, m.currency, m.amount, m.cash_date, m.cash_effect, m.disputed, m.undated,
                       ci.instrument_id
                FROM ledger_replay_monetary_component m
                JOIN ledger_operation o ON o.id = m.operation_id
                LEFT JOIN ledger_payout_instrument ci ON ci.operation_id = o.id
                WHERE o.ledger_id = :ledger AND ((m.cash_date > :after AND m.cash_date <= :end) OR m.undated)
                ORDER BY m.cash_date
                """;
        var moneyQuery = jdbc.sql(moneySql).param("ledger", scope.ledger()).param("end", end);
        if (afterDate != null) moneyQuery = moneyQuery.param("after", afterDate);
        var money = moneyQuery.query((r, i) -> new Money(
                r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getString(4), r.getBigDecimal(5),
                r.getObject(6, LocalDate.class), r.getBoolean(7), r.getBoolean(8), r.getBoolean(9),
                r.getObject(10, Long.class))).list();
        // Broker facts are monetary subtotals only; their imported history does not authorize a position replay here.
        if (!includeReconciledNonManual && !scope.manual()) return new Facts(scope, List.of(), List.of(), money);

        String eventsSql = afterDate == null ? """
                SELECT f.target_id, f.instrument_id, CASE WHEN f.component = 'OPENING' THEN 'OPENING'
                       ELSE coalesce(b.event_kind, o.kind) END AS kind,
                       f.effective_date, coalesce(a.replacement_quantity, f.quantity) AS quantity,
                       b.nominal_before, coalesce(b.nominal_after,p.nominal_amount) AS nominal_after,
                       coalesce(b.nominal_currency,p.nominal_currency) AS nominal_currency,
                       p.cost_currency, p.cost_amount, a.id IS NOT NULL AS adjusted,
                       b.settlement_date AS settlement_date, c.cash_date, NULL::uuid AS principal_cash_operation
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
                       b.nominal_before, b.nominal_after, b.nominal_currency, NULL, NULL, false, b.settlement_date,
                       c.cash_date, pc.cash_operation_id
                FROM ledger_bond_event b JOIN ledger_replay_operation o ON o.id = b.operation_id
                LEFT JOIN ledger_bond_principal_cash pc ON pc.effect_id = o.id
                LEFT JOIN ledger_cash_movement c ON c.operation_id = pc.cash_operation_id
                WHERE o.ledger_id = :ledger AND (b.effective_date <= :end OR c.cash_date <= :end)
                    AND b.event_kind IN ('AMORTIZATION','REDEMPTION')
                ORDER BY 4
                """ : """
                SELECT f.target_id, f.instrument_id, CASE WHEN f.component = 'OPENING' THEN 'OPENING'
                       ELSE coalesce(b.event_kind, o.kind) END AS kind,
                       f.effective_date, coalesce(a.replacement_quantity, f.quantity) AS quantity,
                       b.nominal_before, coalesce(b.nominal_after,p.nominal_amount) AS nominal_after,
                       coalesce(b.nominal_currency,p.nominal_currency) AS nominal_currency,
                       p.cost_currency, p.cost_amount, a.id IS NOT NULL AS adjusted,
                       b.settlement_date AS settlement_date, c.cash_date, NULL::uuid AS principal_cash_operation
                FROM ledger_position_fact f
                LEFT JOIN ledger_replay_operation o ON o.id = f.target_id
                LEFT JOIN ledger_position_opening p ON p.id = f.target_id AND f.component = 'OPENING'
                LEFT JOIN ledger_bond_event b ON b.operation_id = o.id
                LEFT JOIN ledger_cash_movement c ON c.operation_id = o.id
                LEFT JOIN ledger_active_position_adjustment a ON a.ledger_id = f.ledger_id
                    AND a.instrument_id = f.instrument_id AND a.target_id = f.target_id AND a.target_kind = f.component
                WHERE f.ledger_id = :ledger AND ((f.effective_date > :after AND f.effective_date <= :end)
                    OR (c.cash_date > :after AND c.cash_date <= :end))
                UNION ALL
                SELECT o.id, b.instrument_id, b.event_kind, b.effective_date, b.quantity_delta,
                       b.nominal_before, b.nominal_after, b.nominal_currency, NULL, NULL, false, b.settlement_date,
                       c.cash_date, pc.cash_operation_id
                FROM ledger_bond_event b JOIN ledger_replay_operation o ON o.id = b.operation_id
                LEFT JOIN ledger_bond_principal_cash pc ON pc.effect_id = o.id
                LEFT JOIN ledger_cash_movement c ON c.operation_id = pc.cash_operation_id
                WHERE o.ledger_id = :ledger AND ((b.effective_date > :after AND b.effective_date <= :end)
                    OR (c.cash_date > :after AND c.cash_date <= :end))
                    AND b.event_kind IN ('AMORTIZATION','REDEMPTION')
                ORDER BY 4
                """;
        var eventQuery = jdbc.sql(eventsSql).param("ledger", scope.ledger()).param("end", end);
        if (afterDate != null) eventQuery = eventQuery.param("after", afterDate);
        var events = eventQuery.query((r, i) -> new Event(
                r.getObject(1, UUID.class), r.getLong(2), r.getString(3), r.getObject(4, LocalDate.class),
                r.getBigDecimal(5), r.getBigDecimal(6), r.getBigDecimal(7), r.getString(8),
                r.getString(9), r.getBigDecimal(10), r.getBoolean(11), r.getObject(12, LocalDate.class),
                r.getObject(13, LocalDate.class), r.getObject(14, UUID.class))).list();

        var ids = Stream.concat(
                Stream.concat(events.stream().map(Event::instrument),
                        money.stream().map(Money::instrumentId).filter(java.util.Objects::nonNull)),
                extraInstrumentIds.stream()).distinct().toList();
        var instruments = ids.isEmpty() ? List.<Instrument>of() : jdbc.sql("""
                SELECT id, ticker, isin, currency, name FROM securities WHERE id IN (:ids) ORDER BY id
                """).param("ids", ids).query((r,i) -> new Instrument(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5))).list();
        return new Facts(scope, instruments, events, money);
    }
}
