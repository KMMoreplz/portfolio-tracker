-- Trusted independent statements are inserted outside the browser/runtime.
CREATE TABLE broker_cash_statement (
    account_id UUID NOT NULL REFERENCES ledger_account(id),
    evidence_digest TEXT NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    movement_id UUID NOT NULL,
    revision INTEGER NOT NULL CHECK (revision BETWEEN 1 AND 2147483646),
    action TEXT NOT NULL CHECK (action IN ('BOOK','CANCEL')),
    booked_on DATE NOT NULL,
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL CHECK (amount <> 0 AND scale(amount) <= 9),
    PRIMARY KEY (account_id,evidence_digest)
);
CREATE TABLE broker_cash_revision (
    account_id UUID NOT NULL REFERENCES ledger_account(id),
    movement_id UUID NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    action TEXT NOT NULL CHECK (action IN ('BOOK','CANCEL')),
    booked_on DATE NOT NULL,
    evidence_id UUID NOT NULL REFERENCES ledger_broker_observation(id),
    operation_id UUID NOT NULL REFERENCES ledger_operation(id),
    origin_id UUID NOT NULL REFERENCES ledger_broker_observation(id),
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL,
    PRIMARY KEY (account_id,movement_id,revision)
);
