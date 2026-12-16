-- Source history is not ledger evidence. Do not infer the source of previous jobs.
ALTER TABLE broker_import_job
    ADD COLUMN source_environment text,
    ADD COLUMN source_ref text,
    ADD COLUMN synchronized_at timestamptz,
    ADD CONSTRAINT broker_job_source_scope CHECK (
        (source_environment IS NULL AND source_ref IS NULL AND synchronized_at IS NULL)
        OR (source_environment IS NOT NULL AND source_environment IN ('SANDBOX','PRODUCTION')
            AND source_ref IS NOT NULL AND length(source_ref) BETWEEN 1 AND 1024));
CREATE INDEX broker_source_job_latest ON broker_import_job
    (account_id, source_environment, source_ref, created_at DESC, run_id DESC) WHERE source_ref IS NOT NULL;

CREATE TABLE broker_source_observation (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES ledger_account(id),
    environment text NOT NULL CHECK (environment IN ('SANDBOX','PRODUCTION')),
    source_ref text NOT NULL CHECK (length(source_ref) BETWEEN 1 AND 1024),
    evidence_digest text NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    first_run uuid NOT NULL REFERENCES broker_import_job(run_id),
    payload bytea NOT NULL CHECK (octet_length(payload)>0 AND encode(sha256(payload),'hex')=evidence_digest),
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(account_id, environment, source_ref, evidence_digest)
);
CREATE INDEX broker_source_history_order ON broker_source_observation
    (account_id, environment, source_ref, received_at DESC, id DESC);

CREATE TABLE telegram_broker_share (
    account_id uuid PRIMARY KEY REFERENCES ledger_account(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES telegram_binding(user_id) ON DELETE CASCADE,
    binding_generation uuid NOT NULL,
    deposit_id uuid NOT NULL,
    version uuid NOT NULL
);
