-- Runtime owns no objects, cannot change the schema or Flyway history.
GRANT SELECT, INSERT ON users, price_quotes TO portfolio_runtime;
-- TelegramLinkService locks the user row. PostgreSQL requires UPDATE on at least one column
-- for SELECT FOR UPDATE; do not grant modification of the identity or password hash.
GRANT UPDATE (created_at) ON users TO portfolio_runtime;
GRANT SELECT, INSERT, UPDATE ON securities, user_settings, telegram_rate_limit TO portfolio_runtime;
GRANT SELECT, INSERT, DELETE ON dividend_events TO portfolio_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON portfolio, position, transactions, telegram_link_intent, telegram_binding TO portfolio_runtime;
GRANT USAGE ON SEQUENCE users_id_seq, securities_id_seq, transactions_id_seq, dividend_events_id_seq,
    portfolio_id_seq, position_id_seq TO portfolio_runtime;
-- E3.1: revoke this column grant and public USAGE for market after the verified cutover.
GRANT SELECT (ticker) ON position TO market_runtime;
