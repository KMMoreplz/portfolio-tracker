-- Run context and source bytes never enter the E4 wire envelope.
CREATE TABLE broker_sync.import_acquisition (
    run_id UUID PRIMARY KEY REFERENCES broker_sync.import_run(run_id),
    command TEXT NOT NULL,
    stopped TEXT CHECK (stopped IN ('CURSOR_CYCLE','CURSOR_REJECTED','INVALID_RESPONSE','SOURCE_HTTP'))
);
CREATE TABLE broker_sync.import_acquired_page (
    run_id UUID NOT NULL REFERENCES broker_sync.import_acquisition(run_id),
    sequence INTEGER NOT NULL,
    next_cursor BYTEA,
    next_cursor_digest TEXT CHECK (next_cursor_digest ~ '^[0-9a-f]{64}$'),
    raw_page BYTEA NOT NULL,
    PRIMARY KEY (run_id,sequence),
    UNIQUE (run_id,next_cursor_digest),
    FOREIGN KEY (run_id,sequence) REFERENCES broker_sync.import_page(run_id,sequence),
    CHECK ((next_cursor IS NULL) = (next_cursor_digest IS NULL))
);
ALTER TABLE broker_sync.outbox ADD COLUMN suppressed_at TIMESTAMPTZ;
ALTER TABLE broker_sync.outbox ADD CHECK (suppressed_at IS NULL OR published_at IS NULL);
