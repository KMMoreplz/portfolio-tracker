CREATE TABLE broker_import_job (
    run_id UUID PRIMARY KEY REFERENCES broker_import_run_identity(run_id),
    account_id UUID NOT NULL REFERENCES ledger_account(id),
    source_step TEXT NOT NULL DEFAULT 'START',
    reviewed_through INTEGER NOT NULL DEFAULT 0 CHECK (reviewed_through >= 0),
    reviewed_pending INTEGER NOT NULL DEFAULT 0 CHECK (reviewed_pending >= 0),
    reviewed_conflicts INTEGER NOT NULL DEFAULT 0 CHECK (reviewed_conflicts >= 0),
    retry_count INTEGER NOT NULL DEFAULT 0 CHECK (retry_count BETWEEN 0 AND 6),
    retry_at TIMESTAMPTZ NOT NULL DEFAULT '-infinity',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX broker_import_job_account ON broker_import_job(account_id,created_at DESC);
