CREATE FUNCTION ledger_check_bond_trade_cash()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    has_cash boolean;
BEGIN
    IF NEW.event_kind IN ('BUY', 'SELL') THEN
        EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %I.ledger_cash_movement WHERE operation_id = $1)',
            TG_TABLE_SCHEMA) INTO has_cash USING NEW.operation_id;
        IF NOT has_cash THEN
            RAISE EXCEPTION 'A confirmed bond trade requires a cash movement'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_trade_requires_cash';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

-- A bond event must exist before its cash movement. Check completeness at the end of the transaction.
CREATE CONSTRAINT TRIGGER ledger_bond_trade_requires_cash AFTER INSERT ON ledger_bond_event
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_bond_trade_cash();

CREATE FUNCTION ledger_check_instrument_history_mode()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_id uuid;
    opposite_table text := CASE TG_TABLE_NAME WHEN 'ledger_bond_event'
        THEN 'ledger_instrument_movement' ELSE 'ledger_bond_event' END;
    clashes boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT ledger_id FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO journal_id USING NEW.operation_id;
    -- Let the parent guard/FK reject missing or invalid operation headers.
    IF journal_id IS NULL THEN
        RETURN NEW;
    END IF;

    -- Use the same write guard on both routes so one snapshot cannot miss the other route's first write.
    EXECUTE pg_catalog.format('INSERT INTO %I.ledger_trade_write_guard (ledger_id) VALUES ($1)
        ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
        TG_TABLE_SCHEMA) USING journal_id;
    EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %1$I.%2$I m
        JOIN %1$I.ledger_operation o ON o.id = m.operation_id WHERE o.ledger_id = $1 AND m.instrument_id = $2)',
        TG_TABLE_SCHEMA, opposite_table) INTO clashes USING journal_id, NEW.instrument_id;
    IF clashes THEN
        RAISE EXCEPTION 'Bond and ordinary facts cannot share an instrument history'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_instrument_history_mode';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_instrument_history_mode BEFORE INSERT ON ledger_bond_event
    FOR EACH ROW EXECUTE FUNCTION ledger_check_instrument_history_mode();
CREATE TRIGGER ledger_instrument_history_mode BEFORE INSERT ON ledger_instrument_movement
    FOR EACH ROW EXECUTE FUNCTION ledger_check_instrument_history_mode();
