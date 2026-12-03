-- A dated statement can explicitly establish that a holding is empty. Absence of a row does not.
ALTER TABLE ledger_position_opening
    DROP CONSTRAINT ledger_position_opening_quantity_check,
    ADD CONSTRAINT ledger_position_opening_quantity_check
        CHECK (quantity >= 0 AND quantity < 1e20 AND scale(quantity) <= 9),
    ADD CONSTRAINT ledger_position_empty_opening_no_basis
        CHECK (quantity <> 0 OR (cost_amount IS NULL AND nominal_amount IS NULL));
