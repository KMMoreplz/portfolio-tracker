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
    IF (operation_kind IN ('DEPOSIT', 'SELL', 'DIVIDEND', 'COUPON', 'TAX_REFUND', 'BOND_PRINCIPAL_CREDIT') AND NEW.amount < 0)
        OR (operation_kind IN ('BUY', 'WITHDRAWAL', 'ACCOUNT_FEE', 'TAX_PAYMENT') AND NEW.amount > 0) THEN
        RAISE EXCEPTION 'Cash movement direction contradicts the operation kind'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_cash_movement_kind_direction';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_check_operation_owner()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_owner bigint;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.owner_id FROM %1$I.account_ledger l
        JOIN %1$I.ledger_account a ON a.id = l.account_id WHERE l.id = $1', TG_TABLE_SCHEMA)
        INTO journal_owner USING NEW.ledger_id;
    IF journal_owner IS DISTINCT FROM NEW.recorded_by THEN
        RAISE EXCEPTION 'Operation recorder must own the journal account'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_operation_matches_owner';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_operation_matches_owner BEFORE INSERT ON ledger_operation
    FOR EACH ROW EXECUTE FUNCTION ledger_check_operation_owner();

CREATE FUNCTION ledger_check_instrument_movement_kind()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    operation_kind text;
BEGIN
    EXECUTE pg_catalog.format('SELECT kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO operation_kind USING NEW.operation_id;
    IF ((operation_kind = 'BUY' AND NEW.quantity > 0) OR (operation_kind = 'SELL' AND NEW.quantity < 0))
        IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Instrument movement direction or kind contradicts the trade'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_instrument_movement_matches_trade';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_instrument_movement_matches_trade BEFORE INSERT ON ledger_instrument_movement
    FOR EACH ROW EXECUTE FUNCTION ledger_check_instrument_movement_kind();
