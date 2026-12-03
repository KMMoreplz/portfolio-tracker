-- An overlay records a replacement for one immutable instrument fact, not a second trade.
CREATE VIEW ledger_position_fact WITH (security_invoker = true) AS
SELECT o.ledger_id, m.instrument_id, o.id AS target_id, m.trade_date AS effective_date,
    m.quantity, false AS bond, 'INSTRUMENT' AS component
FROM ledger_instrument_movement m JOIN ledger_operation o ON o.id = m.operation_id
JOIN ledger_cash_movement c ON c.operation_id = o.id
WHERE o.kind IN ('BUY', 'SELL')
UNION ALL
SELECT o.ledger_id, b.instrument_id, o.id, b.effective_date, b.quantity_delta, true, 'BOND_EVENT'
FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
WHERE b.event_kind IN ('BUY', 'SELL')
UNION ALL
SELECT ledger_id, instrument_id, id, as_of, quantity, bond, 'OPENING' FROM ledger_position_opening;

CREATE TABLE ledger_position_adjustment (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL REFERENCES account_ledger (id),
    instrument_id BIGINT NOT NULL REFERENCES securities (id),
    target_id UUID NOT NULL,
    target_kind TEXT NOT NULL CHECK (target_kind IN ('OPENING', 'INSTRUMENT', 'BOND_EVENT')),
    basis_quantity NUMERIC NOT NULL CHECK (basis_quantity <> 0 AND abs(basis_quantity) < 1e20 AND scale(basis_quantity) <= 9),
    replacement_quantity NUMERIC NOT NULL CHECK (replacement_quantity <> 0 AND abs(replacement_quantity) < 1e20
        AND scale(replacement_quantity) <= 9),
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 1000),
    provenance TEXT NOT NULL CHECK (length(btrim(provenance)) BETWEEN 1 AND 1000),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
    CHECK (sign(basis_quantity) = sign(replacement_quantity) AND basis_quantity <> replacement_quantity)
);
CREATE INDEX ledger_position_adjustment_target ON ledger_position_adjustment (ledger_id, instrument_id, target_id, target_kind);

CREATE TABLE ledger_position_adjustment_cancellation (
    id UUID PRIMARY KEY,
    adjustment_id UUID NOT NULL UNIQUE REFERENCES ledger_position_adjustment (id),
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 1000),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp
);

CREATE VIEW ledger_active_position_adjustment WITH (security_invoker = true) AS
SELECT a.* FROM ledger_position_adjustment a LEFT JOIN ledger_position_adjustment_cancellation c ON c.adjustment_id = a.id
WHERE c.id IS NULL;

CREATE FUNCTION ledger_check_position_adjustment()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_owner bigint;
    fact_quantity numeric;
    bond_mode boolean;
    has_conflict boolean;
    already_active boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.owner_id FROM %1$I.account_ledger l
        JOIN %1$I.ledger_account a ON a.id = l.account_id WHERE l.id = $1
        AND (a.mode = ''MANUAL'' OR EXISTS (SELECT 1 FROM %1$I.ledger_broker_scope bs WHERE bs.ledger_id = l.id))',
        TG_TABLE_SCHEMA)
        INTO journal_owner USING NEW.ledger_id;
    IF journal_owner IS DISTINCT FROM NEW.recorded_by THEN
        RAISE EXCEPTION 'Adjustment recorder must own the journal account'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_adjustment_matches_owner';
    END IF;
    EXECUTE pg_catalog.format('INSERT INTO %I.ledger_trade_write_guard (ledger_id) VALUES ($1)
        ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
        TG_TABLE_SCHEMA) USING NEW.ledger_id;
    -- An ambiguous local target (including colliding event IDs) cannot authorize an adjustment.
    EXECUTE pg_catalog.format('SELECT min(f.quantity), bool_or(f.bond), bool_or(EXISTS (
        SELECT 1 FROM %1$I.ledger_broker_decision d WHERE d.operation_id = f.target_id
            AND d.ledger_id = f.ledger_id AND d.conflicting_component = f.component))
        FROM %1$I.ledger_position_fact f WHERE f.ledger_id = $1 AND f.instrument_id = $2 AND f.target_id = $3 AND f.component = $4
        HAVING count(*) = 1', TG_TABLE_SCHEMA) INTO fact_quantity, bond_mode, has_conflict
        USING NEW.ledger_id, NEW.instrument_id, NEW.target_id, NEW.target_kind;
    IF fact_quantity IS DISTINCT FROM NEW.basis_quantity OR has_conflict
        OR (bond_mode AND NEW.replacement_quantity <> trunc(NEW.replacement_quantity)) THEN
        RAISE EXCEPTION 'Adjustment needs a matching, undisputed position fact'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_adjustment_matches_fact';
    END IF;
    EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %I.ledger_active_position_adjustment
        WHERE ledger_id = $1 AND instrument_id = $2 AND target_id = $3 AND target_kind = $4)', TG_TABLE_SCHEMA)
        INTO already_active USING NEW.ledger_id, NEW.instrument_id, NEW.target_id, NEW.target_kind;
    IF already_active THEN
        RAISE EXCEPTION 'Position fact already has an active adjustment'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_adjustment_one_active';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_position_adjustment_matches_fact BEFORE INSERT ON ledger_position_adjustment
    FOR EACH ROW EXECUTE FUNCTION ledger_check_position_adjustment();

CREATE FUNCTION ledger_check_position_cancellation()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    author_id bigint;
    journal_id uuid;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.recorded_by, a.ledger_id FROM %1$I.ledger_position_adjustment a
        JOIN %1$I.account_ledger l ON l.id = a.ledger_id JOIN %1$I.ledger_account ac ON ac.id = l.account_id
        WHERE a.id = $1 AND ac.owner_id = a.recorded_by', TG_TABLE_SCHEMA)
        INTO author_id, journal_id USING NEW.adjustment_id;
    IF author_id IS DISTINCT FROM NEW.recorded_by THEN
        RAISE EXCEPTION 'Cancellation must be recorded by the current owner and adjustment author'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_position_cancellation_matches_author';
    END IF;
    EXECUTE pg_catalog.format('INSERT INTO %I.ledger_trade_write_guard (ledger_id) VALUES ($1)
        ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
        TG_TABLE_SCHEMA) USING journal_id;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_position_cancellation_matches_author BEFORE INSERT ON ledger_position_adjustment_cancellation
    FOR EACH ROW EXECUTE FUNCTION ledger_check_position_cancellation();
