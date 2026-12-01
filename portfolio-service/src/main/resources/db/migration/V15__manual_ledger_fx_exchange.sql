ALTER TABLE ledger_operation DROP CONSTRAINT ledger_operation_kind_check,
    ADD CONSTRAINT ledger_operation_kind_check CHECK (kind IN (
        'DEPOSIT', 'BUY', 'SELL', 'DIVIDEND', 'WITHDRAWAL',
        'COUPON', 'ACCOUNT_FEE', 'TAX_PAYMENT', 'TAX_REFUND', 'FX_EXCHANGE'));

CREATE TABLE ledger_fx_exchange (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    debit_currency TEXT NOT NULL CHECK (debit_currency ~ '^[A-Z]{3}$'),
    debit_amount NUMERIC NOT NULL CHECK (debit_amount < 0 AND debit_amount > -1e20 AND scale(debit_amount) <= 9),
    debit_date DATE NOT NULL CHECK (isfinite(debit_date)),
    credit_currency TEXT NOT NULL CHECK (credit_currency ~ '^[A-Z]{3}$'),
    credit_amount NUMERIC NOT NULL CHECK (credit_amount > 0 AND credit_amount < 1e20 AND scale(credit_amount) <= 9),
    credit_date DATE NOT NULL CHECK (isfinite(credit_date)),
    CONSTRAINT ledger_fx_distinct_currencies CHECK (debit_currency <> credit_currency)
);

CREATE FUNCTION ledger_check_fx_exchange_kind()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    operation_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;
    IF operation_kind IS DISTINCT FROM 'FX_EXCHANGE' THEN
        RAISE EXCEPTION 'FX legs must belong to an exchange operation'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_fx_exchange_kind';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_fx_exchange_kind BEFORE INSERT ON ledger_fx_exchange
    FOR EACH ROW EXECUTE FUNCTION ledger_check_fx_exchange_kind();

-- Neither of the two FX legs belongs in the single-movement table.
CREATE OR REPLACE FUNCTION ledger_enforce_cash_movement_kind_direction()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    operation_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;
    IF operation_kind = 'FX_EXCHANGE' THEN
        RAISE EXCEPTION 'Exchange requires two distinct cash legs'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_fx_exchange_uses_two_legs';
    END IF;
    IF (operation_kind IN ('DIVIDEND', 'COUPON', 'TAX_REFUND') AND NEW.amount < 0)
        OR (operation_kind IN ('WITHDRAWAL', 'ACCOUNT_FEE', 'TAX_PAYMENT') AND NEW.amount > 0) THEN
        RAISE EXCEPTION 'Cash movement direction contradicts the operation kind'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_cash_movement_kind_direction';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_check_fx_fee()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    operation_kind text;
    compatible boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;
    IF operation_kind = 'FX_EXCHANGE' THEN
        EXECUTE pg_catalog.format('SELECT $2 = ''SEPARATE'' OR (debit_currency = $3 AND debit_date = $4
            AND debit_amount <= $5) OR (credit_currency = $3 AND credit_date = $4)
            FROM %I.ledger_fx_exchange WHERE operation_id = $1', TG_TABLE_SCHEMA)
            INTO compatible USING NEW.operation_id, NEW.treatment, NEW.currency, NEW.cash_date, NEW.amount;
        IF compatible IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'FX fee must be linked to a recorded exchange and compatible cash leg'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_fx_fee_requires_exchange';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_fx_fee_requires_exchange BEFORE INSERT ON ledger_fee
    FOR EACH ROW EXECUTE FUNCTION ledger_check_fx_fee();
