ALTER TABLE ledger_operation DROP CONSTRAINT ledger_operation_kind_check,
    ADD CONSTRAINT ledger_operation_kind_check CHECK (kind IN (
        'DEPOSIT', 'BUY', 'SELL', 'DIVIDEND', 'WITHDRAWAL',
        'COUPON', 'ACCOUNT_FEE', 'TAX_PAYMENT', 'TAX_REFUND'));

CREATE OR REPLACE FUNCTION ledger_enforce_cash_movement_kind_direction()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    operation_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;

    IF (operation_kind IN ('DIVIDEND', 'COUPON', 'TAX_REFUND') AND NEW.amount < 0)
        OR (operation_kind IN ('WITHDRAWAL', 'ACCOUNT_FEE', 'TAX_PAYMENT') AND NEW.amount > 0) THEN
        RAISE EXCEPTION 'Cash movement direction contradicts the operation kind'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_cash_movement_kind_direction';
    END IF;

    RETURN NEW;
END;
$$;
