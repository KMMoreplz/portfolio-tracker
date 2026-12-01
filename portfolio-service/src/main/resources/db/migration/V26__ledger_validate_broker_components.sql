CREATE OR REPLACE FUNCTION ledger_check_canonical_evidence()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    expected text[];
    supplied text[];
    accepted boolean;
    op_id uuid;
    op_source text;
    op_kind text;
    bond_kind text;
    required_components text[];
BEGIN
    IF TG_TABLE_NAME = 'ledger_operation' THEN
        op_id := NEW.id;
        op_source := NEW.source;
        op_kind := NEW.kind;
    ELSE
        op_id := NEW.operation_id;
        EXECUTE pg_catalog.format('SELECT source, kind FROM %I.ledger_operation WHERE id = $1', TG_TABLE_SCHEMA)
            INTO op_source, op_kind USING op_id;
    END IF;
    IF op_source IS DISTINCT FROM 'BROKER' THEN RETURN NEW; END IF;

    IF op_kind = 'BOND_EVENT' THEN
        EXECUTE pg_catalog.format('SELECT event_kind FROM %I.ledger_bond_event WHERE operation_id = $1', TG_TABLE_SCHEMA)
            INTO bond_kind USING op_id;
    END IF;
    required_components := CASE
        WHEN op_kind IN ('BUY', 'SELL') THEN ARRAY['CASH', 'INSTRUMENT']
        WHEN op_kind = 'FX_EXCHANGE' THEN ARRAY['FX_DEBIT', 'FX_CREDIT']
        WHEN op_kind = 'BOND_EVENT' AND bond_kind IN ('BUY', 'SELL') THEN ARRAY['BOND_EVENT', 'CASH']
        WHEN op_kind = 'BOND_EVENT' THEN ARRAY['BOND_EVENT']
        ELSE ARRAY['CASH']
    END;
    EXECUTE pg_catalog.format('SELECT ARRAY(SELECT component FROM (
        SELECT ''CASH'' AS component FROM %1$I.ledger_cash_movement WHERE operation_id = $1
        UNION ALL SELECT ''INSTRUMENT'' FROM %1$I.ledger_instrument_movement WHERE operation_id = $1
        UNION ALL SELECT ''FEE'' FROM %1$I.ledger_fee WHERE operation_id = $1
        UNION ALL SELECT ''DIVIDEND_TAX'' FROM %1$I.ledger_dividend_tax WHERE operation_id = $1
        UNION ALL SELECT ''ACCRUED_INTEREST'' FROM %1$I.ledger_bond_accrued_interest WHERE operation_id = $1
        UNION ALL SELECT ''FX_DEBIT'' FROM %1$I.ledger_fx_exchange WHERE operation_id = $1
        UNION ALL SELECT ''FX_CREDIT'' FROM %1$I.ledger_fx_exchange WHERE operation_id = $1
        UNION ALL SELECT ''BOND_EVENT'' FROM %1$I.ledger_bond_event WHERE operation_id = $1
    ) facts ORDER BY component),
    ARRAY(SELECT component FROM %1$I.ledger_component_origin WHERE operation_id = $1 ORDER BY component),
    EXISTS(SELECT 1 FROM %1$I.ledger_broker_decision WHERE operation_id = $1 AND status = ''CONFIRMED'')',
    TG_TABLE_SCHEMA) INTO expected, supplied, accepted USING op_id;
    IF NOT accepted OR NOT (required_components <@ expected) OR expected IS DISTINCT FROM supplied THEN
        RAISE EXCEPTION 'A broker operation requires a confirmed decision and provenance for each recorded component'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_operation_requires_evidence';
    END IF;
    RETURN NEW;
END;
$$;
-- Recheck old headers if another component is appended in a later transaction.
DO $$
DECLARE
    table_name text;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
        'ledger_cash_movement', 'ledger_instrument_movement', 'ledger_fee', 'ledger_dividend_tax',
        'ledger_bond_accrued_interest', 'ledger_fx_exchange', 'ledger_bond_event', 'ledger_component_origin'
    ] LOOP
        EXECUTE pg_catalog.format('CREATE CONSTRAINT TRIGGER ledger_component_requires_evidence AFTER INSERT ON %I
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_canonical_evidence()', table_name);
    END LOOP;
END;
$$;
