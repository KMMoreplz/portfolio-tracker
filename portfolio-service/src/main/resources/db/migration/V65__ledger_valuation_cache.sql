CREATE TABLE ledger_valuation_state (
    ledger_id UUID PRIMARY KEY REFERENCES account_ledger (id),
    revision BIGINT NOT NULL DEFAULT 1
);

CREATE TABLE ledger_valuation_slice (
    ledger_id UUID NOT NULL REFERENCES account_ledger (id),
    valuation_date DATE NOT NULL,
    ledger_revision BIGINT NOT NULL,
    total_rub NUMERIC(38, 18),
    securities_rub NUMERIC(38, 18),
    reason VARCHAR(64),
    state_json TEXT,
    computed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (ledger_id, valuation_date)
);

CREATE FUNCTION ledger_invalidate_valuation_cache(target_ledger uuid, from_date date, schema_name text)
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    updated_rows integer;
BEGIN
    IF target_ledger IS NULL THEN
        RETURN;
    END IF;
    EXECUTE pg_catalog.format(
        'UPDATE %I.ledger_valuation_state SET revision = revision + 1 WHERE ledger_id = $1',
        schema_name
    ) USING target_ledger;
    GET DIAGNOSTICS updated_rows = ROW_COUNT;
    IF updated_rows > 0 THEN
        IF from_date IS NULL THEN
            EXECUTE pg_catalog.format(
                'DELETE FROM %I.ledger_valuation_slice WHERE ledger_id = $1',
                schema_name
            ) USING target_ledger;
        ELSE
            EXECUTE pg_catalog.format(
                'DELETE FROM %I.ledger_valuation_slice WHERE ledger_id = $1 AND valuation_date >= $2',
                schema_name
            ) USING target_ledger, from_date;
        END IF;
    END IF;
END;
$$;

CREATE FUNCTION ledger_op_lookup_invalidate(op_id uuid, from_date date, schema_name text)
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    target_ledger uuid;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT ledger_id FROM %I.ledger_operation WHERE id = $1',
        schema_name
    ) INTO target_ledger USING op_id;
    EXECUTE pg_catalog.format(
        'SELECT %I.ledger_invalidate_valuation_cache($1, $2, $3)',
        schema_name
    ) USING target_ledger, from_date, schema_name;
END;
$$;

CREATE FUNCTION ledger_trg_inv_cash_date() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, NEW.cash_date, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_trade_date() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, NEW.trade_date, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_bond_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, LEAST(NEW.effective_date, coalesce(NEW.settlement_date, NEW.effective_date)), TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_fx_exchange() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, LEAST(NEW.debit_date, NEW.credit_date), TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_effect_time() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, NEW.effect_day, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_op_all() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_op_lookup_invalidate($1, NULL, $2)', TG_TABLE_SCHEMA)
        USING NEW.operation_id, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_opening() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_invalidate_valuation_cache($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.ledger_id, NEW.as_of, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_adjustment() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    affected_date date;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT min(effective_date) FROM %I.ledger_position_fact WHERE ledger_id = $1 AND target_id = $2 AND component = $3',
        TG_TABLE_SCHEMA
    ) INTO affected_date USING NEW.ledger_id, NEW.target_id, NEW.target_kind;
    EXECUTE pg_catalog.format('SELECT %I.ledger_invalidate_valuation_cache($1, $2, $3)', TG_TABLE_SCHEMA)
        USING NEW.ledger_id, affected_date, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_adjustment_cancel() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_ledger uuid;
    affected_date date;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT a.ledger_id, min(f.effective_date)
         FROM %1$I.ledger_position_adjustment a
         LEFT JOIN %1$I.ledger_position_fact f
           ON f.ledger_id = a.ledger_id AND f.target_id = a.target_id AND f.component = a.target_kind
         WHERE a.id = $1
         GROUP BY a.ledger_id',
        TG_TABLE_SCHEMA
    ) INTO target_ledger, affected_date USING NEW.adjustment_id;
    EXECUTE pg_catalog.format('SELECT %I.ledger_invalidate_valuation_cache($1, $2, $3)', TG_TABLE_SCHEMA)
        USING target_ledger, affected_date, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger_trg_inv_ledger_all() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE pg_catalog.format('SELECT %I.ledger_invalidate_valuation_cache($1, NULL, $2)', TG_TABLE_SCHEMA)
        USING NEW.ledger_id, TG_TABLE_SCHEMA;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_cash_movement_invalidate AFTER INSERT OR UPDATE ON ledger_cash_movement
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_cash_date();
CREATE TRIGGER ledger_instrument_movement_invalidate AFTER INSERT OR UPDATE ON ledger_instrument_movement
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_trade_date();
CREATE TRIGGER ledger_bond_event_invalidate AFTER INSERT OR UPDATE ON ledger_bond_event
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_bond_event();
CREATE TRIGGER ledger_bond_accrued_interest_invalidate AFTER INSERT OR UPDATE ON ledger_bond_accrued_interest
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_cash_date();
CREATE TRIGGER ledger_fee_invalidate AFTER INSERT OR UPDATE ON ledger_fee
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_cash_date();
CREATE TRIGGER ledger_dividend_tax_invalidate AFTER INSERT OR UPDATE ON ledger_dividend_tax
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_cash_date();
CREATE TRIGGER ledger_fx_exchange_invalidate AFTER INSERT OR UPDATE ON ledger_fx_exchange
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_fx_exchange();
CREATE TRIGGER ledger_effect_time_invalidate AFTER INSERT OR UPDATE ON ledger_effect_time
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_effect_time();
CREATE TRIGGER ledger_broker_cancellation_invalidate AFTER INSERT OR UPDATE ON ledger_broker_cancellation
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_op_all();
CREATE TRIGGER ledger_position_opening_invalidate AFTER INSERT OR UPDATE ON ledger_position_opening
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_opening();
CREATE TRIGGER ledger_position_adjustment_invalidate AFTER INSERT OR UPDATE ON ledger_position_adjustment
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_adjustment();
CREATE TRIGGER ledger_position_adjustment_cancellation_invalidate AFTER INSERT OR UPDATE ON ledger_position_adjustment_cancellation
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_adjustment_cancel();
CREATE TRIGGER ledger_manual_operation_revision_invalidate AFTER INSERT OR UPDATE ON ledger_manual_operation_revision
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_ledger_all();
CREATE TRIGGER ledger_broker_decision_invalidate AFTER INSERT OR UPDATE ON ledger_broker_decision
    FOR EACH ROW EXECUTE FUNCTION ledger_trg_inv_ledger_all();
