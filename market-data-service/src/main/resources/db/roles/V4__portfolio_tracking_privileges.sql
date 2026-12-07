GRANT SELECT ON portfolio_tracking_mapping TO market_runtime;
GRANT SELECT, INSERT, UPDATE (snapshot_id, through_seq, confirmed_at, ids, route_tickers)
    ON portfolio_tracking_snapshot TO market_runtime;
