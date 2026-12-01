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
                SELECT b.event_kind, b.effective_date, b.settlement_date, b.quantity_delta,
                    b.nominal_currency, b.nominal_before, b.nominal_after
                FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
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
                    SELECT 1 FROM ledger_operation op
                    JOIN ledger_instrument_movement movement ON movement.operation_id = op.id
                    WHERE op.ledger_id = :ledger AND movement.instrument_id = :instrument
                        AND op.kind = 'SELL' AND movement.trade_date >= :day
                )
                """).param("ledger", ledgerId).param("instrument", instrumentId).param("day", day)
                .query(Boolean.class).single();
    }

    List<TradeFact> trades(UUID ledgerId, long instrumentId) {
        return jdbc.sql("""
                SELECT op.kind, movement.trade_date, movement.quantity, movement.price_currency, cash.currency,
                    cash.amount, fee.currency AS fee_currency, fee.amount AS fee_amount, fee.treatment
                FROM ledger_operation op
                JOIN ledger_instrument_movement movement ON movement.operation_id = op.id
                JOIN ledger_cash_movement cash ON cash.operation_id = op.id
                LEFT JOIN ledger_fee fee ON fee.operation_id = op.id
                WHERE op.ledger_id = :ledger AND movement.instrument_id = :instrument
                    AND op.kind IN ('BUY', 'SELL')
                ORDER BY movement.trade_date
                """).param("ledger", ledgerId).param("instrument", instrumentId)
                .query((rs, row) -> new TradeFact("BUY".equals(rs.getString("kind")),
                        rs.getObject("trade_date", LocalDate.class), rs.getBigDecimal("quantity"),
                        rs.getString("price_currency"), rs.getString("currency"),
                        rs.getBigDecimal("amount"), rs.getString("fee_currency"), rs.getBigDecimal("fee_amount"),
                        FeeTreatment.INCLUDED_IN_CASH.name().equals(rs.getString("treatment"))))
                .list();
    }

    record TradeFact(boolean isPurchase, LocalDate tradeDate, BigDecimal quantity, String priceCurrency,
                     String cashCurrency, BigDecimal cashAmount, String feeCurrency, BigDecimal feeAmount,
                     boolean feeIncluded) {
        TradeFact {
            if (quantity.signum() != (isPurchase ? 1 : -1) || cashAmount.signum() != (isPurchase ? -1 : 1)) {
                throw new IllegalStateException("Manual trade kind conflicts with its recorded movement");
            }
        }
    }

    Map<String, BigDecimal> cashTotals(UUID ledgerId, LocalDate asOf) {
        return jdbc.sql("""
                SELECT m.currency, sum(m.amount) AS total
                FROM ledger_monetary_component m JOIN ledger_operation o ON o.id = m.operation_id
                WHERE o.ledger_id = :ledger AND m.cash_effect AND m.cash_date <= :asOf
                GROUP BY m.currency
                """).param("ledger", ledgerId).param("asOf", asOf).query((rs, row) ->
                        Map.entry(rs.getString("currency"), rs.getBigDecimal("total"))).list().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
