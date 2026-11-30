GRANT SELECT, INSERT ON price_quotes TO market_runtime;
GRANT SELECT, INSERT, DELETE ON tracked_tickers TO market_runtime;
GRANT USAGE ON SEQUENCE price_quotes_id_seq TO market_runtime;
