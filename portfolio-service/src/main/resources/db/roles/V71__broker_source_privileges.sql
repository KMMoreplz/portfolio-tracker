GRANT SELECT, INSERT ON broker_source_observation TO portfolio_runtime;
GRANT UPDATE (synchronized_at) ON broker_import_job TO portfolio_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON telegram_broker_share TO portfolio_runtime;
