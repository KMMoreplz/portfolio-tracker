package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.ManualLedgerService.Account;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.FeeTreatment;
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

    void insertOperation(long ownerId, UUID ledgerId, UUID operation, String kind) {
        jdbc.sql("""
                INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
                VALUES (:id, :ledger, :kind, 'MANUAL', 'CONFIRMED', :owner)
                """).param("id", operation).param("ledger", ledgerId).param("kind", kind).param("owner", ownerId).update();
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

    void lockTrades(UUID ledgerId) {
        // Change a real row version so an older Repeatable Read snapshot cannot admit a second sale.
        jdbc.sql("""
                INSERT INTO ledger_trade_write_guard (ledger_id) VALUES (:ledger)
                ON CONFLICT (ledger_id) DO UPDATE
                SET write_marker = NOT ledger_trade_write_guard.write_marker
                """).param("ledger", ledgerId).update();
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

    Map<String, BigDecimal> cashTotals(UUID ledgerId) {
        return jdbc.sql("""
                SELECT currency, sum(amount) AS total FROM (
                    SELECT cash.currency, cash.amount FROM ledger_cash_movement cash
                    JOIN ledger_operation op ON op.id = cash.operation_id
                    WHERE op.ledger_id = :ledger
                    UNION ALL
                    SELECT fee.currency, fee.amount FROM ledger_fee fee
                    JOIN ledger_operation op ON op.id = fee.operation_id
                    WHERE op.ledger_id = :ledger AND fee.treatment = 'SEPARATE'
                ) AS booked GROUP BY currency
                """).param("ledger", ledgerId).query((rs, row) ->
                        Map.entry(rs.getString("currency"), rs.getBigDecimal("total"))).list().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
