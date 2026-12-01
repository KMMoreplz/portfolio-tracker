-- A confirmed tax linked to a confirmed dividend. An included tax is descriptive, not a second booking.
CREATE TABLE ledger_dividend_tax (
    operation_id UUID PRIMARY KEY REFERENCES ledger_cash_movement (operation_id),
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL CHECK (amount < 0 AND amount > -1e20 AND scale(amount) <= 9),
    cash_date DATE NOT NULL CHECK (isfinite(cash_date)),
    treatment TEXT NOT NULL CHECK (treatment IN ('SEPARATE', 'INCLUDED_IN_CASH'))
);

CREATE FUNCTION ledger_validate_dividend_tax()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    parent_kind text;
    payout_currency text;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT op.kind, cash.currency FROM %1$I.ledger_operation op
         JOIN %1$I.ledger_cash_movement cash ON cash.operation_id = op.id WHERE op.id = $1', TG_TABLE_SCHEMA)
        INTO parent_kind, payout_currency USING NEW.operation_id;

    IF parent_kind IS NOT NULL AND parent_kind <> 'DIVIDEND' THEN
        RAISE EXCEPTION 'Dividend tax must refer to a dividend credit'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_dividend_tax_parent_kind';
    END IF;
    IF payout_currency IS NOT NULL AND NEW.treatment = 'INCLUDED_IN_CASH' AND NEW.currency <> payout_currency THEN
        RAISE EXCEPTION 'Included dividend tax must have the currency of the credit'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_dividend_tax_included_currency';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_dividend_tax_validate_parent
    BEFORE INSERT ON ledger_dividend_tax
    FOR EACH ROW EXECUTE FUNCTION ledger_validate_dividend_tax();
