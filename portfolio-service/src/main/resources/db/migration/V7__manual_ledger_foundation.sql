-- New manual accounts only; there is no import or linkage to legacy portfolios here.
CREATE TABLE ledger_account (
    id UUID PRIMARY KEY,
    owner_id BIGINT NOT NULL REFERENCES users (id),
    mode TEXT NOT NULL CHECK (mode = 'MANUAL')
);

CREATE TABLE account_ledger (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL UNIQUE REFERENCES ledger_account (id)
);

CREATE TABLE ledger_operation (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL REFERENCES account_ledger (id),
    kind TEXT NOT NULL CHECK (kind IN ('DEPOSIT', 'BUY')),
    source TEXT NOT NULL CHECK (source = 'MANUAL'),
    status TEXT NOT NULL CHECK (status = 'CONFIRMED'),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp
);

CREATE TABLE ledger_cash_movement (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL CHECK (amount <> 0 AND abs(amount) < 1e20 AND scale(amount) <= 9),
    cash_date DATE NOT NULL CHECK (isfinite(cash_date))
);

CREATE TABLE ledger_instrument_movement (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    instrument_id BIGINT NOT NULL REFERENCES securities (id),
    quantity NUMERIC NOT NULL CHECK (quantity > 0 AND quantity < 1e20 AND scale(quantity) <= 9),
    unit_price NUMERIC NOT NULL CHECK (unit_price >= 0 AND unit_price < 1e20 AND scale(unit_price) <= 9),
    price_currency TEXT NOT NULL CHECK (price_currency ~ '^[A-Z]{3}$'),
    trade_date DATE NOT NULL CHECK (isfinite(trade_date))
);

-- A separate fee is a cash outflow in its own currency/date. An included fee describes
-- a component of the already recorded trade cash movement, not an extra outflow.
CREATE TABLE ledger_fee (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL CHECK (amount < 0 AND amount > -1e20 AND scale(amount) <= 9),
    cash_date DATE NOT NULL CHECK (isfinite(cash_date)),
    treatment TEXT NOT NULL CHECK (treatment IN ('SEPARATE', 'INCLUDED_IN_CASH'))
);
