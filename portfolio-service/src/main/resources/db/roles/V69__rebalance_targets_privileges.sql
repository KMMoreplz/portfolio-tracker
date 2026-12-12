REVOKE ALL ON rebalance_target FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON rebalance_target TO portfolio_runtime;
