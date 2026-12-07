-- Verified routing aliases are populated by the market catalog owner, never inferred from portfolio tickers.
CREATE TABLE portfolio_tracking_mapping (
    namespace TEXT NOT NULL CHECK (btrim(namespace) <> ''),
    epoch UUID NOT NULL,
    mapping_revision TEXT NOT NULL CHECK (btrim(mapping_revision) <> ''),
    instrument_id TEXT NOT NULL CHECK (instrument_id ~ '^[1-9][0-9]{0,18}$'),
    route_ticker TEXT NOT NULL CHECK (route_ticker ~ '^[A-Z0-9][A-Z0-9._-]{0,31}$'),
    venue TEXT NOT NULL CHECK (btrim(venue) <> ''),
    evidence_ref TEXT NOT NULL CHECK (btrim(evidence_ref) <> ''),
    PRIMARY KEY (namespace, epoch, mapping_revision, instrument_id),
    UNIQUE (namespace, epoch, mapping_revision, route_ticker)
);

CREATE TABLE portfolio_tracking_snapshot (
    namespace TEXT NOT NULL,
    epoch UUID NOT NULL,
    mapping_revision TEXT NOT NULL,
    snapshot_id UUID NOT NULL,
    through_seq BIGINT NOT NULL CHECK (through_seq >= 0),
    confirmed_at TIMESTAMPTZ NOT NULL,
    ids JSONB NOT NULL CHECK (jsonb_typeof(ids) = 'array'),
    route_tickers JSONB NOT NULL CHECK (jsonb_typeof(route_tickers) = 'array'),
    PRIMARY KEY (namespace, epoch, mapping_revision),
    CHECK (jsonb_array_length(ids) = jsonb_array_length(route_tickers))
);
