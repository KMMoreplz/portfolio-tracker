CREATE TABLE portfolio_outbox (
    event_id           UUID PRIMARY KEY,
    topic              TEXT NOT NULL CHECK (topic <> ''),
    partition_key      TEXT NOT NULL CHECK (partition_key <> ''),
    aggregate_sequence BIGINT NOT NULL CHECK (aggregate_sequence > 0),
    payload            TEXT NOT NULL CHECK (payload <> ''),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    CONSTRAINT portfolio_outbox_topic_key_sequence UNIQUE (topic, partition_key, aggregate_sequence)
);
