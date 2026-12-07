CREATE SCHEMA IF NOT EXISTS broker_sync;
CREATE TABLE broker_sync.import_account (
    account_id UUID PRIMARY KEY,
    generation BIGINT NOT NULL CHECK (generation > 0)
);
CREATE TABLE broker_sync.import_run (
    run_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES broker_sync.import_account(account_id),
    generation BIGINT NOT NULL CHECK (generation > 0),
    context_digest TEXT NOT NULL CHECK (context_digest ~ '^[0-9a-f]{64}$'),
    mode TEXT NOT NULL CHECK (mode IN ('live','bootstrap','replay')),
    checkpoint INTEGER NOT NULL DEFAULT 0 CHECK (checkpoint >= 0),
    last_digest TEXT,
    exhausted BOOLEAN NOT NULL DEFAULT false,
    terminal_digest TEXT,
    conflict BOOLEAN NOT NULL DEFAULT false,
    UNIQUE(account_id,generation)
);
CREATE TABLE broker_sync.import_page (
    run_id UUID NOT NULL REFERENCES broker_sync.import_run(run_id),
    sequence INTEGER NOT NULL CHECK (sequence > 0),
    digest TEXT NOT NULL,
    event_id UUID NOT NULL UNIQUE,
    PRIMARY KEY(run_id,sequence)
);
CREATE TABLE broker_sync.raw_observation (
    run_id UUID NOT NULL,
    sequence INTEGER NOT NULL,
    observation_id UUID NOT NULL,
    raw_evidence TEXT NOT NULL,
    PRIMARY KEY(run_id,sequence,observation_id),
    FOREIGN KEY(run_id,sequence) REFERENCES broker_sync.import_page(run_id,sequence)
);
CREATE TABLE broker_sync.outbox (
    event_id UUID PRIMARY KEY, topic TEXT NOT NULL, partition_key TEXT NOT NULL,
    aggregate_sequence BIGINT NOT NULL CHECK (aggregate_sequence > 0), payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0), next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    published_at TIMESTAMPTZ, dead_at TIMESTAMPTZ,
    UNIQUE(topic,partition_key,aggregate_sequence), CHECK (published_at IS NULL OR dead_at IS NULL)
);
CREATE INDEX broker_outbox_pending ON broker_sync.outbox(next_attempt_at,created_at,event_id)
    WHERE published_at IS NULL AND dead_at IS NULL;
CREATE INDEX broker_outbox_unpublished_key ON broker_sync.outbox(topic,partition_key,aggregate_sequence)
    WHERE published_at IS NULL;
CREATE TABLE broker_sync.ack_inbox (event_id UUID PRIMARY KEY, content_digest TEXT NOT NULL);
CREATE TABLE broker_sync.import_ack (
    source_event_id UUID PRIMARY KEY REFERENCES broker_sync.outbox(event_id),
    outcome TEXT NOT NULL CHECK (outcome IN ('received','partial','applied','pending','empty','conflict','superseded'))
);
