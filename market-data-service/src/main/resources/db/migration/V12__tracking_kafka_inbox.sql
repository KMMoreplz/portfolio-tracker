CREATE TABLE market_data.tracking_event_inbox (
    event_id UUID PRIMARY KEY,
    content_digest TEXT NOT NULL CHECK (content_digest ~ '^[0-9a-f]{64}$')
);
CREATE TABLE market_data.tracking_event_watermark (
    namespace TEXT NOT NULL,
    epoch UUID NOT NULL,
    required_sequence BIGINT NOT NULL CHECK (required_sequence > 0),
    PRIMARY KEY (namespace,epoch)
);
