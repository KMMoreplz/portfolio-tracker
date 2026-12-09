GRANT SELECT, INSERT ON broker_import_job TO portfolio_runtime;
GRANT UPDATE (source_step,reviewed_through,reviewed_pending,reviewed_conflicts,retry_count,retry_at) ON broker_import_job TO portfolio_runtime;
