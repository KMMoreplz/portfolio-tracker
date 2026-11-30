-- Migrator owns the objects. No new grants to market or PUBLIC.
GRANT SELECT, INSERT ON ledger_account, account_ledger, ledger_operation,
    ledger_cash_movement, ledger_instrument_movement, ledger_fee TO portfolio_runtime;
