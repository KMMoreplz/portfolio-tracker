ALTER TABLE ledger_operation DROP CONSTRAINT ledger_operation_kind_check,
    ADD CONSTRAINT ledger_operation_kind_check CHECK (kind IN ('DEPOSIT', 'BUY', 'SELL'));

-- Positive quantity is a purchase; negative quantity is a delivery out of the account.
ALTER TABLE ledger_instrument_movement DROP CONSTRAINT ledger_instrument_movement_quantity_check,
    ADD CONSTRAINT ledger_instrument_movement_quantity_check
        CHECK (quantity <> 0 AND abs(quantity) < 1e20 AND scale(quantity) <= 9);

-- Only this marker is mutable; trade facts remain append-only.
CREATE TABLE ledger_trade_write_guard (
    ledger_id UUID PRIMARY KEY REFERENCES account_ledger (id),
    write_marker BOOLEAN NOT NULL DEFAULT FALSE
);
