CREATE TABLE ledger_payout_instrument (
    operation_id UUID PRIMARY KEY REFERENCES ledger_operation (id),
    instrument_id BIGINT NOT NULL REFERENCES securities (id)
);

CREATE FUNCTION ledger_check_payout_instrument()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    op_kind text;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT kind FROM %I.ledger_operation WHERE id = $1',
        TG_TABLE_SCHEMA
    ) INTO op_kind USING NEW.operation_id;
    IF op_kind IS NULL OR op_kind NOT IN ('DIVIDEND', 'COUPON') THEN
        RAISE EXCEPTION 'Payout instrument link requires DIVIDEND or COUPON operation'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_payout_instrument_kind';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_payout_instrument_kind
    BEFORE INSERT ON ledger_payout_instrument
    FOR EACH ROW EXECUTE FUNCTION ledger_check_payout_instrument();
