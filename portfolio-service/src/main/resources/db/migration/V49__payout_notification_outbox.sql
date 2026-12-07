CREATE TABLE payout_notification_candidate (
    owner_id BIGINT NOT NULL REFERENCES users(id),
    effect_id UUID NOT NULL REFERENCES ledger_operation(id),
    kind TEXT NOT NULL CHECK (kind IN ('dividend','coupon')),
    route TEXT NOT NULL CHECK (route = 'telegram'),
    event_id UUID NOT NULL UNIQUE,
    PRIMARY KEY (owner_id,effect_id,kind,route)
);
CREATE SEQUENCE payout_notification_sequence;
