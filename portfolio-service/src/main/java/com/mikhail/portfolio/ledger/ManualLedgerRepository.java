package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.ManualLedgerService.Account;
import com.mikhail.portfolio.ledger.ManualLedgerService.AccruedInterest;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.CurrencyExchange;
import com.mikhail.portfolio.ledger.ManualLedgerService.DividendTax;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
import com.mikhail.portfolio.ledger.ManualLedgerService.Nominal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Repository
class ManualLedgerRepository {
    private final JdbcClient jdbc;

    ManualLedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insertAccount(long ownerId, Account account) {
        jdbc.sql("INSERT INTO ledger_account (id, owner_id, mode) VALUES (:id, :owner, 'MANUAL')")
                .param("id", account.accountId()).param("owner", ownerId).update();
        jdbc.sql("INSERT INTO account_ledger (id, account_id) VALUES (:id, :account)")
                .param("id", account.ledgerId()).param("account", account.accountId()).update();
    }

    Optional<UUID> findLedger(long ownerId, UUID accountId) {
        return jdbc.sql("""
                SELECT l.id FROM account_ledger l
                JOIN ledger_account a ON a.id = l.account_id
                WHERE a.id = :account AND a.owner_id = :owner AND a.mode = 'MANUAL'
                """).param("account", accountId).param("owner", ownerId).query(UUID.class).optional();
    }

    record PositionLedger(UUID id, boolean broker) {}

    Optional<PositionLedger> findPositionLedger(long ownerId, UUID accountId) {
        return jdbc.sql("""
                SELECT l.id, a.mode = 'BROKER' AS broker FROM account_ledger l JOIN ledger_account a ON a.id = l.account_id
                WHERE a.id = :account AND a.owner_id = :owner AND (a.mode = 'MANUAL' OR EXISTS (
                    SELECT 1 FROM ledger_broker_scope b WHERE b.ledger_id = l.id))
                """).param("account", accountId).param("owner", ownerId).query((rs, row) ->
                    new PositionLedger(rs.getObject("id", UUID.class), rs.getBoolean("broker"))).optional();
    }

    boolean hasPositionFacts(UUID ledger, long instrument, LocalDate asOf) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_position_fact WHERE ledger_id = :ledger
                    AND instrument_id = :instrument AND effective_date <= :day)
                """).param("ledger", ledger).param("instrument", instrument).param("day", asOf).query(Boolean.class).single();
    }

    record Opening(UUID id, long instrumentId, LocalDate asOf, BigDecimal quantity, String provenance,
                   ManualLedgerService.OpeningCost cost, boolean bond, Nominal nominal) {}

    Optional<Opening> opening(UUID ledgerId, long instrumentId) {
        return opening(ledgerId, instrumentId, false);
    }

    Optional<Opening> effectiveOpening(UUID ledgerId, long instrumentId) {
        return opening(ledgerId, instrumentId, true);
    }

    private Optional<Opening> opening(UUID ledgerId, long instrumentId, boolean withAdjustment) {
        return jdbc.sql("""
                SELECT o.id, o.as_of, coalesce(a.replacement_quantity, o.quantity) AS quantity, o.provenance,
                    CASE WHEN a.id IS NULL THEN o.cost_currency END AS cost_currency,
                    o.cost_amount, o.bond, o.nominal_currency, o.nominal_amount
                FROM ledger_position_opening o LEFT JOIN ledger_active_position_adjustment a ON :adjusted
                    AND a.ledger_id = o.ledger_id AND a.instrument_id = o.instrument_id AND a.target_id = o.id
                    AND a.target_kind = 'OPENING'
                WHERE o.ledger_id = :ledger AND o.instrument_id = :instrument
                """).param("ledger", ledgerId).param("instrument", instrumentId).param("adjusted", withAdjustment).query((rs, row) -> {
                    var currency = rs.getString("cost_currency");
                    var nominalCurrency = rs.getString("nominal_currency");
                    return new Opening(rs.getObject("id", UUID.class), instrumentId, rs.getObject("as_of", LocalDate.class),
                            rs.getBigDecimal("quantity"), rs.getString("provenance"), currency == null ? null
                            : new ManualLedgerService.OpeningCost(currency, rs.getBigDecimal("cost_amount")), rs.getBoolean("bond"),
                            nominalCurrency == null ? null : new Nominal(nominalCurrency, rs.getBigDecimal("nominal_amount")));
                }).optional();
    }

    void insertOpening(UUID ledgerId, long owner, Opening opening) {
        var cost = opening.cost();
        var nominal = opening.nominal();
        jdbc.sql("""
                INSERT INTO ledger_position_opening (id, ledger_id, instrument_id, as_of, quantity, provenance,
                    cost_currency, cost_amount, bond, nominal_currency, nominal_amount, recorded_by)
                VALUES (:id, :ledger, :instrument, :day, :quantity, :provenance, :costCurrency, :cost,
                    :bond, :nominalCurrency, :nominal, :owner)
                """).param("id", opening.id()).param("ledger", ledgerId).param("instrument", opening.instrumentId())
                .param("day", opening.asOf()).param("quantity", opening.quantity()).param("provenance", opening.provenance())
                .param("costCurrency", cost == null ? null : cost.currency()).param("cost", cost == null ? null : cost.amount())
                .param("bond", opening.bond()).param("nominalCurrency", nominal == null ? null : nominal.currency())
                .param("nominal", nominal == null ? null : nominal.amount()).param("owner", owner).update();
    }

    boolean instrumentExists(long instrumentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM securities WHERE id = :id)")
                .param("id", instrumentId).query(Boolean.class).single();
    }

    record PositionFact(BigDecimal quantity, LocalDate effectiveDate, boolean bond, String component, boolean conflicted) {}

    Optional<PositionFact> positionFact(UUID ledger, long instrument, UUID operation) {
        var matches = jdbc.sql("""
                SELECT f.quantity, f.effective_date, f.bond, f.component, EXISTS (SELECT 1 FROM ledger_broker_decision d
                    WHERE d.ledger_id = f.ledger_id AND d.operation_id = f.target_id
                    AND d.conflicting_component = f.component) AS disputed
                FROM ledger_position_fact f WHERE f.ledger_id = :ledger AND f.instrument_id = :instrument AND f.target_id = :target
                LIMIT 2
                """).param("ledger", ledger).param("instrument", instrument).param("target", operation)
                .query((rs, row) -> new PositionFact(rs.getBigDecimal("quantity"),
                        rs.getObject("effective_date", LocalDate.class), rs.getBoolean("bond"), rs.getString("component"), rs.getBoolean("disputed"))).list();
        if (matches.size() > 1) throw new IllegalArgumentException("Position fact ID is ambiguous");
        return matches.stream().findFirst();
    }

    boolean hasPositionConflict(UUID ledger, long instrument, LocalDate end) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_instrument_movement m JOIN ledger_replay_operation o ON o.id = m.operation_id
                    JOIN ledger_broker_decision d ON d.operation_id = o.id AND d.conflicting_component = 'INSTRUMENT'
                    LEFT JOIN ledger_effect_time t ON t.operation_id = o.id AND t.component = 'INSTRUMENT'
                    WHERE o.ledger_id = :ledger AND m.instrument_id = :instrument
                        AND (m.trade_date <= :day OR (t.operation_id IS NOT NULL AND t.effect_day IS NULL)))
                OR EXISTS (SELECT 1 FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
                    JOIN ledger_broker_decision d ON d.operation_id = o.id AND d.conflicting_component = 'BOND_EVENT'
                    WHERE o.ledger_id = :ledger AND b.instrument_id = :instrument AND b.effective_date <= :day)
                OR EXISTS (SELECT 1 FROM ledger_active_position_adjustment a JOIN ledger_instrument_movement m ON m.operation_id = a.target_id
                    JOIN ledger_broker_cancellation c ON c.operation_id = a.target_id AND c.component = 'INSTRUMENT'
                    WHERE a.ledger_id = :ledger AND a.instrument_id = :instrument AND a.target_kind = 'INSTRUMENT' AND m.trade_date <= :day)
                """).param("ledger", ledger).param("instrument", instrument).param("day", end).query(Boolean.class).single();
    }

    boolean hasUndatedTrade(UUID ledger, long instrument) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_instrument_movement m JOIN ledger_replay_operation o ON o.id = m.operation_id
                    JOIN ledger_effect_time t ON t.operation_id = o.id AND t.component = 'INSTRUMENT'
                    WHERE o.ledger_id = :ledger AND m.instrument_id = :instrument AND t.effect_day IS NULL
                    AND NOT EXISTS (SELECT 1 FROM ledger_broker_cancellation c WHERE c.operation_id = o.id AND c.component = 'INSTRUMENT'))
                """).param("ledger", ledger).param("instrument", instrument).query(Boolean.class).single();
    }

    boolean hasActivePositionAdjustment(UUID ledger, long instrument, LocalDate end) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_active_position_adjustment a JOIN ledger_position_fact f
                    ON f.ledger_id = a.ledger_id AND f.instrument_id = a.instrument_id AND f.target_id = a.target_id AND f.component = a.target_kind
                    WHERE a.ledger_id = :ledger AND a.instrument_id = :instrument AND f.effective_date <= :day)
                """).param("ledger", ledger).param("instrument", instrument).param("day", end).query(Boolean.class).single();
    }

    List<ManualLedgerService.PositionAdjustmentEvent> adjustments(UUID ledger, long instrument) {
        return jdbc.sql("""
                SELECT a.id, a.target_id, a.target_kind, a.basis_quantity, a.replacement_quantity, a.reason, a.provenance, a.recorded_by,
                    a.recorded_at, c.id AS cancel_id, c.reason AS cancel_reason, c.recorded_at AS cancelled_at
                FROM ledger_position_adjustment a LEFT JOIN ledger_position_adjustment_cancellation c ON c.adjustment_id = a.id
                WHERE a.ledger_id = :ledger AND a.instrument_id = :instrument ORDER BY a.recorded_at, a.id
                """).param("ledger", ledger).param("instrument", instrument).query((rs, row) ->
                    new ManualLedgerService.PositionAdjustmentEvent(rs.getObject("id", UUID.class),
                            rs.getObject("target_id", UUID.class), rs.getString("target_kind"), rs.getBigDecimal("basis_quantity"),
                            rs.getBigDecimal("replacement_quantity"), rs.getString("reason"), rs.getString("provenance"),
                            rs.getLong("recorded_by"), rs.getObject("recorded_at", OffsetDateTime.class),
                            rs.getObject("cancel_id", UUID.class), rs.getString("cancel_reason"),
                            rs.getObject("cancelled_at", OffsetDateTime.class))).list();
    }

    void insertAdjustment(UUID ledger, long instrument, long owner, String targetKind, ManualLedgerService.PositionAdjustment command) {
        jdbc.sql("""
                INSERT INTO ledger_position_adjustment (id, ledger_id, instrument_id, target_id, target_kind, basis_quantity,
                    replacement_quantity, reason, provenance, recorded_by)
                VALUES (:id, :ledger, :instrument, :target, :kind, :basis, :quantity, :reason, :provenance, :owner)
                """).param("id", command.commandId()).param("ledger", ledger).param("instrument", instrument)
                .param("target", command.operationId()).param("kind", targetKind).param("basis", command.expectedQuantity()).param("quantity", command.quantity())
                .param("reason", command.reason()).param("provenance", command.provenance()).param("owner", owner).update();
    }

    void insertAdjustmentCancellation(UUID adjustment, long owner, ManualLedgerService.PositionCancellation command) {
        jdbc.sql("""
                INSERT INTO ledger_position_adjustment_cancellation (id, adjustment_id, reason, recorded_by)
                VALUES (:id, :adjustment, :reason, :owner)
                """).param("id", command.commandId()).param("adjustment", adjustment)
                .param("reason", command.reason()).param("owner", owner).update();
    }

    void insertOperation(ManualLedgerService.Target target, UUID operation, String kind) {
        jdbc.sql("""
                INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                VALUES (:id, :ledger, :kind, :source, 'CONFIRMED', :owner)
                """).param("id", operation).param("ledger", target.ledgerId()).param("kind", kind)
                .param("source", target.source().name()).param("owner", target.ownerId()).update();
    }

    void insertCashMovement(UUID operation, Cash cash) {
        jdbc.sql("""
                INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                VALUES (:operation, :currency, :amount, :day)
                """).param("operation", operation).param("currency", cash.currency())
                .param("amount", cash.amount()).param("day", cash.date()).update();
    }

    void insertInstrumentMovement(UUID operation, long instrumentId, BigDecimal quantity, BigDecimal unitPrice,
                                  String priceCurrency, LocalDate tradeDate) {
        jdbc.sql("""
                INSERT INTO ledger_instrument_movement
                    (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                VALUES (:operation, :instrument, :quantity, :price, :currency, :day)
                """).param("operation", operation).param("instrument", instrumentId)
                .param("quantity", quantity).param("price", unitPrice)
                .param("currency", priceCurrency).param("day", tradeDate).update();
    }

    void insertFee(UUID operation, Fee fee) {
        jdbc.sql("""
                INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                VALUES (:operation, :currency, :amount, :day, :treatment)
                """).param("operation", operation).param("currency", fee.cash().currency())
                .param("amount", fee.cash().amount()).param("day", fee.cash().date())
                .param("treatment", fee.treatment().name()).update();
    }

    void insertCurrencyExchange(UUID operation, CurrencyExchange exchange) {
        Cash debit = exchange.debit();
        Cash credit = exchange.credit();
        jdbc.sql("""
                INSERT INTO ledger_fx_exchange (operation_id, debit_currency, debit_amount, debit_date,
                                                credit_currency, credit_amount, credit_date)
                VALUES (:operation, :debitCurrency, :debitAmount, :debitDate, :creditCurrency, :creditAmount, :creditDate)
                """).param("operation", operation).param("debitCurrency", debit.currency())
                .param("debitAmount", debit.amount()).param("debitDate", debit.date())
                .param("creditCurrency", credit.currency()).param("creditAmount", credit.amount())
                .param("creditDate", credit.date()).update();
    }

    void insertDividendTax(UUID operation, DividendTax tax) {
        jdbc.sql("""
                INSERT INTO ledger_dividend_tax (operation_id, currency, amount, cash_date, treatment)
                VALUES (:operation, :currency, :amount, :day, :treatment)
                """).param("operation", operation).param("currency", tax.cash().currency())
                .param("amount", tax.cash().amount()).param("day", tax.cash().date())
                .param("treatment", tax.treatment().name()).update();
    }

    void insertPayoutInstrument(UUID operation, long instrumentId) {
        jdbc.sql("""
                INSERT INTO ledger_payout_instrument (operation_id, instrument_id)
                VALUES (:operation, :instrument)
                """).param("operation", operation).param("instrument", instrumentId).update();
    }

    void lockTrades(UUID ledgerId) {
        // Change a real row version so an older Repeatable Read snapshot cannot admit a second sale.
        jdbc.sql("""
                INSERT INTO ledger_trade_write_guard (ledger_id) VALUES (:ledger)
                ON CONFLICT (ledger_id) DO UPDATE
                SET write_marker = NOT ledger_trade_write_guard.write_marker
                """).param("ledger", ledgerId).update();
    }

    record BondFact(String kind, LocalDate date, LocalDate settlementDate, BigDecimal quantity,
                    Nominal nominalBefore, Nominal nominal) {}

    void insertBondEvent(UUID operation, long instrument, BondFact event) {
        jdbc.sql("""
                INSERT INTO ledger_bond_event (operation_id, instrument_id, event_kind, effective_date, settlement_date,
                                                quantity_delta, nominal_currency, nominal_before, nominal_after)
                VALUES (:operation, :instrument, :kind, :effective, :settles, :quantity, :currency, :before, :after)
                """).param("operation", operation).param("instrument", instrument).param("kind", event.kind())
                .param("effective", event.date()).param("settles", event.settlementDate(), java.sql.Types.DATE)
                .param("quantity", event.quantity()).param("currency", event.nominal().currency())
                .param("before", event.nominalBefore() == null ? null : event.nominalBefore().amount(), java.sql.Types.NUMERIC)
                .param("after", event.nominal().amount()).update();
    }

    void insertBondAccruedInterest(UUID operation, AccruedInterest interest) {
        Cash cash = interest.cash();
        jdbc.sql("""
                INSERT INTO ledger_bond_accrued_interest (operation_id, currency, amount, cash_date, treatment)
                VALUES (:operation, :currency, :amount, :day, :treatment)
                """).param("operation", operation).param("currency", cash.currency())
                .param("amount", cash.amount()).param("day", cash.date()).param("treatment", interest.treatment().name()).update();
    }

    boolean hasBondPrincipalEffect(UUID ledgerId, UUID effect) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
                    WHERE b.operation_id = :effect AND o.ledger_id = :ledger AND b.event_kind IN ('AMORTIZATION', 'REDEMPTION'))
                """)
                .param("effect", effect).param("ledger", ledgerId).query(Boolean.class).single();
    }

    boolean hasBondPrincipalReceipt(UUID ledgerId, UUID receipt) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_cash_movement c JOIN ledger_operation o ON o.id = c.operation_id
                    WHERE o.ledger_id = :ledger AND c.operation_id = :receipt AND o.kind = 'BOND_PRINCIPAL_CREDIT')
                """).param("ledger", ledgerId).param("receipt", receipt).query(Boolean.class).single();
    }

    boolean linkBondPrincipalCash(long owner, UUID effect, UUID receipt) {
        return jdbc.sql("""
                INSERT INTO ledger_bond_principal_cash (effect_id, cash_operation_id, recorded_by)
                VALUES (:effect, :receipt, :owner) ON CONFLICT DO NOTHING
                """).param("effect", effect).param("receipt", receipt).param("owner", owner).update() == 1;
    }

    List<BondFact> bondEvents(UUID ledgerId, long instrumentId) {
        return jdbc.sql("""
                SELECT b.event_kind, b.effective_date, b.settlement_date, coalesce(a.replacement_quantity, b.quantity_delta) AS quantity_delta,
                    b.nominal_currency, b.nominal_before, b.nominal_after
                FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
                LEFT JOIN ledger_active_position_adjustment a ON a.ledger_id = o.ledger_id
                    AND a.instrument_id = b.instrument_id AND a.target_id = o.id AND a.target_kind = 'BOND_EVENT'
                WHERE o.ledger_id = :ledger AND b.instrument_id = :instrument
                ORDER BY b.effective_date
                """).param("ledger", ledgerId).param("instrument", instrumentId).query((rs, row) -> {
                    var currency = rs.getString("nominal_currency");
                    var prior = rs.getBigDecimal("nominal_before");
                    return new BondFact(rs.getString("event_kind"), rs.getObject("effective_date", LocalDate.class),
                            rs.getObject("settlement_date", LocalDate.class), rs.getBigDecimal("quantity_delta"),
                            prior == null ? null : new Nominal(currency, prior), new Nominal(currency, rs.getBigDecimal("nominal_after")));
                }).list();
    }

    boolean hasOrdinaryTrade(UUID ledgerId, long instrumentId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ledger_instrument_movement m JOIN ledger_operation o ON o.id = m.operation_id
                    WHERE o.ledger_id = :ledger AND m.instrument_id = :instrument AND o.kind IN ('BUY', 'SELL'))
                """).param("ledger", ledgerId).param("instrument", instrumentId).query(Boolean.class).single();
    }

    boolean hasSaleOnOrAfter(UUID ledgerId, long instrumentId, LocalDate day) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM ledger_replay_operation op
                    JOIN ledger_instrument_movement movement ON movement.operation_id = op.id
                    WHERE op.ledger_id = :ledger AND movement.instrument_id = :instrument
                        AND op.kind = 'SELL' AND movement.trade_date >= :day
                )
                """).param("ledger", ledgerId).param("instrument", instrumentId).param("day", day)
                .query(Boolean.class).single();
    }

    List<TradeFact> trades(UUID ledgerId, long instrumentId) {
        return jdbc.sql("""
                SELECT op.kind, movement.trade_date, coalesce(a.replacement_quantity, movement.quantity) AS quantity,
                    a.id IS NOT NULL AS adjusted, movement.price_currency, cash.currency,
                    op.kind = 'BUY' AND EXISTS (SELECT 1 FROM ledger_broker_decision d WHERE d.operation_id = op.id
                        AND d.conflicting_component = 'CASH') AS cash_disputed,
                    op.kind = 'BUY' AND EXISTS (SELECT 1 FROM ledger_broker_decision d WHERE d.operation_id = op.id
                        AND d.conflicting_component = 'FEE') AS fee_disputed,
                    EXISTS (SELECT 1 FROM ledger_broker_cancellation r WHERE r.operation_id = op.id AND r.component = 'CASH') AS cash_canceled,
                    EXISTS (SELECT 1 FROM ledger_broker_cancellation r WHERE r.operation_id = op.id AND r.component = 'FEE') AS fee_canceled,
                    cash.amount, fee.currency AS fee_currency, fee.amount AS fee_amount, fee.treatment,
                    t.time_role, t.granularity, t.original_text, t.comparison_clock, t.basis
                FROM ledger_replay_operation op
                JOIN ledger_instrument_movement movement ON movement.operation_id = op.id
                JOIN ledger_cash_movement cash ON cash.operation_id = op.id
                LEFT JOIN ledger_fee fee ON fee.operation_id = op.id
                LEFT JOIN ledger_effect_time t ON t.operation_id = op.id AND t.component = 'INSTRUMENT'
                LEFT JOIN ledger_active_position_adjustment a ON a.ledger_id = op.ledger_id
                    AND a.instrument_id = movement.instrument_id AND a.target_id = op.id AND a.target_kind = 'INSTRUMENT'
                WHERE op.ledger_id = :ledger AND movement.instrument_id = :instrument
                    AND op.kind IN ('BUY', 'SELL')
                    AND (t.operation_id IS NULL OR t.effect_day IS NOT NULL)
                    AND NOT EXISTS (SELECT 1 FROM ledger_broker_cancellation r WHERE r.operation_id = op.id AND r.component = 'INSTRUMENT')
                ORDER BY movement.trade_date
                """).param("ledger", ledgerId).param("instrument", instrumentId)
                .query((rs, row) -> new TradeFact("BUY".equals(rs.getString("kind")),
                        rs.getObject("trade_date", LocalDate.class), rs.getBigDecimal("quantity"),
                        rs.getString("price_currency"), rs.getString("currency"),
                        rs.getBigDecimal("amount"), rs.getString("fee_currency"), rs.getBigDecimal("fee_amount"),
                        FeeTreatment.INCLUDED_IN_CASH.name().equals(rs.getString("treatment")), rs.getBoolean("adjusted"),
                        rs.getBoolean("cash_disputed"), rs.getBoolean("fee_disputed"), rs.getBoolean("cash_canceled"), rs.getBoolean("fee_canceled"),
                        rs.getString("time_role") == null ? null : new LedgerEffectTime(
                                LedgerEffectTime.Role.valueOf(rs.getString("time_role")),
                                LedgerEffectTime.Granularity.valueOf(rs.getString("granularity")), rs.getString("original_text"),
                                rs.getString("comparison_clock"), rs.getString("basis"), true)))
                .list();
    }

    record TradeFact(boolean isPurchase, LocalDate tradeDate, BigDecimal quantity, String priceCurrency,
                     String cashCurrency, BigDecimal cashAmount, String feeCurrency, BigDecimal feeAmount,
                     boolean feeIncluded, boolean adjusted, boolean cashDisputed, boolean feeDisputed,
                     boolean cashCanceled, boolean feeCanceled, LedgerEffectTime executionTime) {
        TradeFact {
            if (quantity.signum() != (isPurchase ? 1 : -1) || cashAmount.signum() != (isPurchase ? -1 : 1)) {
                throw new IllegalStateException("Manual trade kind conflicts with its recorded movement");
            }
        }
    }

    Map<String, BigDecimal> cashTotals(UUID ledgerId, LocalDate asOf) {
        return jdbc.sql("""
                SELECT m.currency, sum(m.amount) AS total
                FROM ledger_replay_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                WHERE o.ledger_id = :ledger AND m.cash_effect AND NOT m.disputed AND NOT m.undated AND m.cash_date <= :asOf
                GROUP BY m.currency
                """).param("ledger", ledgerId).param("asOf", asOf).query((rs, row) ->
                        Map.entry(rs.getString("currency"), rs.getBigDecimal("total"))).list().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
