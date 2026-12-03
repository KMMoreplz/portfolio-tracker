CREATE TABLE ledger_position_opening (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL REFERENCES account_ledger (id),
    instrument_id BIGINT NOT NULL REFERENCES securities (id),
    as_of DATE NOT NULL CHECK (isfinite(as_of)),
    quantity NUMERIC NOT NULL CHECK (quantity > 0 AND quantity < 1e20 AND scale(quantity) <= 9),
    provenance TEXT NOT NULL CHECK (length(btrim(provenance)) BETWEEN 1 AND 1000),
    cost_currency TEXT CHECK (cost_currency ~ '^[A-Z]{3}$'),
    cost_amount NUMERIC CHECK (cost_amount >= 0 AND cost_amount < 1e20 AND scale(cost_amount) <= 9),
    bond BOOLEAN NOT NULL,
    nominal_currency TEXT CHECK (nominal_currency ~ '^[A-Z]{3}$'),
    nominal_amount NUMERIC CHECK (nominal_amount > 0 AND nominal_amount < 1e20 AND scale(nominal_amount) <= 9),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
    UNIQUE (ledger_id, instrument_id),
    CHECK ((cost_currency IS NULL) = (cost_amount IS NULL)),
    CHECK ((nominal_currency IS NULL) = (nominal_amount IS NULL) AND (bond OR nominal_currency IS NULL)),
    CHECK (NOT bond OR quantity = trunc(quantity))
);

CREATE FUNCTION ledger_check_position_opening()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_owner bigint;
    clashes boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.owner_id FROM %1$I.account_ledger l
        JOIN %1$I.ledger_account a ON a.id = l.account_id WHERE l.id = $1
        AND (a.mode = ''MANUAL'' OR EXISTS (SELECT 1 FROM %1$I.ledger_broker_scope bs WHERE bs.ledger_id = l.id))',
        TG_TABLE_SCHEMA)
        INTO journal_owner USING NEW.ledger_id;
    IF journal_owner IS DISTINCT FROM NEW.recorded_by THEN
        RAISE EXCEPTION 'Opening recorder must own the journal account'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_opening_matches_owner';
    END IF;
    EXECUTE pg_catalog.format('INSERT INTO %I.ledger_trade_write_guard (ledger_id) VALUES ($1)
        ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
        TG_TABLE_SCHEMA) USING NEW.ledger_id;
    EXECUTE pg_catalog.format('SELECT EXISTS (
        SELECT 1 FROM %1$I.ledger_instrument_movement m JOIN %1$I.ledger_operation o ON o.id = m.operation_id
            WHERE o.ledger_id = $1 AND m.instrument_id = $2
        UNION ALL
        SELECT 1 FROM %1$I.ledger_bond_event b JOIN %1$I.ledger_operation o ON o.id = b.operation_id
            WHERE o.ledger_id = $1 AND b.instrument_id = $2)', TG_TABLE_SCHEMA)
        INTO clashes USING NEW.ledger_id, NEW.instrument_id;
    IF clashes THEN
        RAISE EXCEPTION 'An opening requires a position without trade history'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_opening_before_history';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_position_opening_before_history BEFORE INSERT ON ledger_position_opening
    FOR EACH ROW EXECUTE FUNCTION ledger_check_position_opening();

CREATE FUNCTION ledger_check_trade_after_opening()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_id uuid;
    event_day date;
    bond_mode boolean := TG_TABLE_NAME = 'ledger_bond_event';
    clashes boolean;
BEGIN
    IF bond_mode THEN
        event_day := NEW.effective_date;
    ELSE
        event_day := NEW.trade_date;
    END IF;
    EXECUTE pg_catalog.format('SELECT ledger_id FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
        INTO journal_id USING NEW.operation_id;
    IF journal_id IS NULL THEN
        RETURN NEW;
    END IF;
    EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %I.ledger_position_opening
        WHERE ledger_id = $1 AND instrument_id = $2 AND (bond <> $3 OR as_of >= $4))', TG_TABLE_SCHEMA)
        INTO clashes USING journal_id, NEW.instrument_id, bond_mode, event_day;
    IF clashes THEN
        RAISE EXCEPTION 'Trade must follow the opening date and match the position type'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_trade_after_compatible_opening';
    END IF;
    RETURN NEW;
END;
$$;

-- PostgreSQL fires BEFORE triggers in name order. ledger_instrument_history_mode has already locked this journal.
CREATE TRIGGER ledger_trade_after_compatible_opening BEFORE INSERT ON ledger_instrument_movement
    FOR EACH ROW EXECUTE FUNCTION ledger_check_trade_after_opening();
CREATE TRIGGER ledger_trade_after_compatible_opening BEFORE INSERT ON ledger_bond_event
    FOR EACH ROW EXECUTE FUNCTION ledger_check_trade_after_opening();
