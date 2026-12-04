-- Technical reconciliation state for the shadow legacy-position snapshot; not a ledger event sequence.
CREATE TABLE legacy_tracked_snapshot_version (
    singleton         BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    epoch             UUID,
    through_seq       BIGINT NOT NULL DEFAULT 0 CHECK (through_seq >= 0),
    set_digest        TEXT CHECK (set_digest ~ '^[0-9a-f]{64}$'),
    last_confirmed_at TIMESTAMPTZ,
    CONSTRAINT legacy_tracked_version_shape CHECK (
        (through_seq = 0 AND epoch IS NULL AND set_digest IS NULL AND last_confirmed_at IS NULL)
        OR (through_seq > 0 AND epoch IS NOT NULL AND set_digest IS NOT NULL AND last_confirmed_at IS NOT NULL)
    )
);

INSERT INTO legacy_tracked_snapshot_version (singleton) VALUES (true);
