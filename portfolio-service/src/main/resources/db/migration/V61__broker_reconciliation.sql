-- Written by an independent snapshot/coverage verifier, never by browser or transport.
CREATE TABLE broker_import_snapshot (
    run_id UUID PRIMARY KEY REFERENCES broker_import_job(run_id),
    report_day DATE NOT NULL,
    source_cut TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    coverage_proved BOOLEAN NOT NULL,
    comparable_cut BOOLEAN NOT NULL,
    cash TEXT NOT NULL CHECK (jsonb_typeof(cash::jsonb)='object'),
    positions TEXT NOT NULL CHECK (jsonb_typeof(positions::jsonb)='object')
);
CREATE TABLE broker_import_reconciliation (
    run_id UUID PRIMARY KEY REFERENCES broker_import_job(run_id),
    status TEXT NOT NULL CHECK (status IN ('partial','conflict','success')),
    reason TEXT NOT NULL,
    compared INTEGER NOT NULL CHECK (compared>=0),
    mismatches INTEGER NOT NULL CHECK (mismatches>=0),
    checked_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    last_success TIMESTAMPTZ
);
