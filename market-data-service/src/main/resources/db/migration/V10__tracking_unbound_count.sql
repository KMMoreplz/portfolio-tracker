-- Old snapshots keep their proven routes, but cannot claim complete coverage until reconfirmed.
ALTER TABLE market_data.portfolio_tracking_snapshot ADD COLUMN unbound_count BIGINT CHECK (unbound_count >= 0);
