ALTER TABLE portfolio_outbox
    ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    ADD COLUMN published_at TIMESTAMPTZ,
    ADD COLUMN dead_at TIMESTAMPTZ,
    ADD CHECK (published_at IS NULL OR dead_at IS NULL);
CREATE INDEX portfolio_outbox_pending ON portfolio_outbox(next_attempt_at,created_at,event_id)
    WHERE published_at IS NULL AND dead_at IS NULL;
CREATE INDEX portfolio_outbox_unpublished_key ON portfolio_outbox(topic,partition_key,aggregate_sequence)
    WHERE published_at IS NULL;
