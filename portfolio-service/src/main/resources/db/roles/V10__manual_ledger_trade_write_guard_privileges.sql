GRANT SELECT (ledger_id, write_marker), INSERT (ledger_id), UPDATE (write_marker)
    ON TABLE ledger_trade_write_guard TO portfolio_runtime;
