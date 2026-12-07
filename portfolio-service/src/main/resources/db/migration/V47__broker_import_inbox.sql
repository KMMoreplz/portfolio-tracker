CREATE TABLE broker_import_run_identity (
    run_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES ledger_account(id),
    generation BIGINT NOT NULL CHECK (generation > 0),
    UNIQUE(account_id,generation)
);
CREATE TABLE broker_import_authority (
    account_id UUID PRIMARY KEY REFERENCES ledger_account(id),
    run_id UUID NOT NULL UNIQUE,
    generation BIGINT NOT NULL CHECK (generation > 0),
    context_digest TEXT NOT NULL CHECK (context_digest ~ '^[0-9a-f]{64}$'),
    mode TEXT NOT NULL CHECK (mode IN ('live','bootstrap','replay')),
    active BOOLEAN NOT NULL
);
CREATE TABLE broker_import_inbox (event_id UUID PRIMARY KEY, content_digest TEXT NOT NULL);
CREATE TABLE broker_import_run (
    run_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES ledger_account(id),
    generation BIGINT NOT NULL,
    terminal_payload TEXT,
    status TEXT NOT NULL CHECK (status IN ('pending','partial','empty','applied','conflict','superseded')),
    reason TEXT NOT NULL,
    UNIQUE(account_id,generation)
);
CREATE TABLE broker_import_page (
    run_id UUID NOT NULL REFERENCES broker_import_run(run_id),
    sequence INTEGER NOT NULL,
    digest TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY(run_id,sequence)
);
CREATE TABLE broker_import_conflict (
    run_id UUID NOT NULL REFERENCES broker_import_run(run_id),
    digest TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY(run_id,digest)
);
CREATE TABLE broker_import_application (
    run_id UUID NOT NULL,
    sequence INTEGER NOT NULL,
    observation_id UUID NOT NULL REFERENCES ledger_broker_observation(id),
    operation_id UUID NOT NULL REFERENCES ledger_operation(id),
    PRIMARY KEY (run_id,sequence,observation_id),
    FOREIGN KEY (run_id,sequence) REFERENCES broker_import_page(run_id,sequence)
);
CREATE SEQUENCE broker_import_ack_sequence;
