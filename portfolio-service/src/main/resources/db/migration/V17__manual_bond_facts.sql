ALTER TABLE ledger_operation DROP CONSTRAINT ledger_operation_kind_check,
    ADD CONSTRAINT ledger_operation_kind_check CHECK (kind IN (
        'DEPOSIT', 'BUY', 'SELL', 'DIVIDEND', 'WITHDRAWAL',
        'COUPON', 'ACCOUNT_FEE', 'TAX_PAYMENT', 'TAX_REFUND', 'FX_EXCHANGE', 'BOND_EVENT', 'BOND_PRINCIPAL_CREDIT'));

CREATE TABLE ledger_bond_event (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    instrument_id BIGINT NOT NULL REFERENCES securities (id),
    event_kind TEXT NOT NULL,
    effective_date DATE NOT NULL CHECK (isfinite(effective_date)),
    settlement_date DATE CHECK (isfinite(settlement_date) AND settlement_date >= effective_date),
    quantity_delta NUMERIC NOT NULL CHECK (abs(quantity_delta) < 1e20 AND scale(quantity_delta) <= 9),
    nominal_currency TEXT NOT NULL CHECK (nominal_currency ~ '^[A-Z]{3}$'),
    nominal_before NUMERIC CHECK (nominal_before > 0 AND nominal_before < 1e20 AND scale(nominal_before) <= 9),
    nominal_after NUMERIC NOT NULL CHECK (nominal_after >= 0 AND nominal_after < 1e20 AND scale(nominal_after) <= 9),
    CONSTRAINT ledger_bond_event_shape CHECK (
        (event_kind = 'BUY' AND quantity_delta > 0 AND settlement_date IS NOT NULL AND nominal_before IS NULL AND nominal_after > 0)
        OR (event_kind = 'SELL' AND quantity_delta < 0 AND settlement_date IS NOT NULL AND nominal_before IS NULL AND nominal_after > 0)
        OR (event_kind = 'AMORTIZATION' AND quantity_delta = 0 AND settlement_date IS NULL
            AND nominal_before IS NOT NULL AND nominal_before > nominal_after AND nominal_after > 0)
        OR (event_kind = 'REDEMPTION' AND quantity_delta < 0 AND settlement_date IS NOT NULL
            AND nominal_before IS NOT NULL AND nominal_after = 0))
);

CREATE TABLE ledger_bond_accrued_interest (
    operation_id UUID PRIMARY KEY REFERENCES ledger_cash_movement (operation_id),
    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC NOT NULL CHECK (amount <> 0 AND abs(amount) < 1e20 AND scale(amount) <= 9),
    cash_date DATE NOT NULL CHECK (isfinite(cash_date)),
    treatment TEXT NOT NULL CHECK (treatment IN ('SEPARATE', 'INCLUDED_IN_CASH'))
);

-- Attribution is append-only and contributes no additional cash.
CREATE TABLE ledger_bond_principal_cash (
    effect_id UUID PRIMARY KEY REFERENCES ledger_bond_event (operation_id),
    cash_operation_id UUID NOT NULL UNIQUE REFERENCES ledger_cash_movement (operation_id),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp
);

CREATE FUNCTION ledger_check_bond_event_parent()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    parent_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO parent_kind USING NEW.operation_id;
    IF parent_kind IS DISTINCT FROM 'BOND_EVENT' THEN
        RAISE EXCEPTION 'Bond event requires a bond operation'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_event_parent_kind';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_bond_event_parent_kind BEFORE INSERT ON ledger_bond_event
    FOR EACH ROW EXECUTE FUNCTION ledger_check_bond_event_parent();

CREATE FUNCTION ledger_check_bond_accrued_interest()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    compatible boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT b.event_kind IN (''BUY'', ''SELL'') AND sign(c.amount) = sign($2)
        AND ($3 = ''SEPARATE'' OR (c.currency = $4 AND abs(c.amount) >= abs($2)))
        FROM %1$I.ledger_bond_event b JOIN %1$I.ledger_cash_movement c USING (operation_id)
        WHERE b.operation_id = $1', TG_TABLE_SCHEMA)
        INTO compatible USING NEW.operation_id, NEW.amount, NEW.treatment, NEW.currency;
    IF compatible IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Accrued interest contradicts the recorded bond trade'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_accrued_interest_trade';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_bond_accrued_interest_trade BEFORE INSERT ON ledger_bond_accrued_interest
    FOR EACH ROW EXECUTE FUNCTION ledger_check_bond_accrued_interest();

CREATE FUNCTION ledger_check_bond_principal_cash()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    compatible boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT e.event_kind IN (''AMORTIZATION'', ''REDEMPTION'') AND a.owner_id = $2
        AND c.kind = ''BOND_PRINCIPAL_CREDIT'' AND c.ledger_id = o.ledger_id
        FROM %1$I.ledger_bond_event e JOIN %1$I.ledger_operation o ON o.id = e.operation_id
        JOIN %1$I.account_ledger l ON l.id = o.ledger_id JOIN %1$I.ledger_account a ON a.id = l.account_id
        JOIN %1$I.ledger_operation c ON c.id = $3
        WHERE e.operation_id = $1', TG_TABLE_SCHEMA)
        INTO compatible USING NEW.effect_id, NEW.recorded_by, NEW.cash_operation_id;
    IF compatible IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Principal payment needs a matching bond event and owner'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_principal_cash_matches_effect';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_bond_principal_cash_matches_effect BEFORE INSERT ON ledger_bond_principal_cash
    FOR EACH ROW EXECUTE FUNCTION ledger_check_bond_principal_cash();

CREATE OR REPLACE FUNCTION ledger_enforce_cash_movement_kind_direction()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    operation_kind text;
    bond_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;
    IF operation_kind = 'FX_EXCHANGE' THEN
        RAISE EXCEPTION 'Exchange requires two distinct cash legs'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_fx_exchange_uses_two_legs';
    END IF;
    IF operation_kind = 'BOND_EVENT' THEN
        EXECUTE pg_catalog.format('SELECT event_kind FROM %I.ledger_bond_event WHERE operation_id = $1', TG_TABLE_SCHEMA)
            INTO bond_kind USING NEW.operation_id;
        IF bond_kind IS NULL OR bond_kind NOT IN ('BUY', 'SELL')
            OR (bond_kind = 'BUY' AND NEW.amount > 0) OR (bond_kind = 'SELL' AND NEW.amount < 0) THEN
            RAISE EXCEPTION 'Bond cash movement must match a trade, not a principal event'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_trade_cash_kind';
        END IF;
    END IF;
    IF (operation_kind IN ('DIVIDEND', 'COUPON', 'TAX_REFUND', 'BOND_PRINCIPAL_CREDIT') AND NEW.amount < 0)
        OR (operation_kind IN ('WITHDRAWAL', 'ACCOUNT_FEE', 'TAX_PAYMENT') AND NEW.amount > 0) THEN
        RAISE EXCEPTION 'Cash movement direction contradicts the operation kind'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_cash_movement_kind_direction';
    END IF;
    RETURN NEW;
END;
$$;
