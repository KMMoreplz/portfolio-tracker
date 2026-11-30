package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.ManualLedgerService.Account;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import com.mikhail.portfolio.ledger.ManualLedgerService.Fee;
import com.mikhail.portfolio.ledger.ManualLedgerService.Purchase;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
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

    void insertInstrumentMovement(UUID operation, Purchase purchase) {
        jdbc.sql("""
                INSERT INTO ledger_instrument_movement
                    (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                VALUES (:operation, :instrument, :quantity, :price, :currency, :day)
                """).param("operation", operation).param("instrument", purchase.instrumentId())
                .param("quantity", purchase.quantity()).param("price", purchase.unitPrice())
                .param("currency", purchase.priceCurrency()).param("day", purchase.tradeDate()).update();
    }

    void insertFee(UUID operation, Fee fee) {
        jdbc.sql("""
                INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                VALUES (:operation, :currency, :amount, :day, :treatment)
                """).param("operation", operation).param("currency", fee.cash().currency())
                .param("amount", fee.cash().amount()).param("day", fee.cash().date())
                .param("treatment", fee.treatment().name()).update();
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
