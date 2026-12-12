CREATE TABLE rebalance_target (
    account_id UUID PRIMARY KEY REFERENCES ledger_account (id) ON DELETE CASCADE,
    owner_id BIGINT NOT NULL,
    equity_percent SMALLINT NOT NULL CHECK (equity_percent BETWEEN 0 AND 100),
    bond_percent SMALLINT NOT NULL CHECK (bond_percent BETWEEN 0 AND 100),
    deviation_threshold_pp NUMERIC(6, 2) NOT NULL CHECK (deviation_threshold_pp >= 0 AND deviation_threshold_pp <= 100),
    min_amount_rub NUMERIC(18, 2) NOT NULL CHECK (min_amount_rub >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_rebalance_target_sum CHECK (equity_percent + bond_percent = 100)
);

CREATE INDEX idx_rebalance_target_owner ON rebalance_target (owner_id, account_id);

CREATE FUNCTION rebalance_target_check_owner()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $$
DECLARE
    matches boolean;
BEGIN
    EXECUTE pg_catalog.format(
        'SELECT EXISTS (SELECT 1 FROM %I.ledger_account WHERE id = $1 AND owner_id = $2)',
        TG_TABLE_SCHEMA
    ) INTO matches USING NEW.account_id, NEW.owner_id;
    IF NOT matches THEN
        RAISE EXCEPTION 'Account % does not belong to owner %', NEW.account_id, NEW.owner_id
            USING ERRCODE = '23503';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION rebalance_target_check_owner() FROM PUBLIC;

CREATE TRIGGER trg_rebalance_target_owner
BEFORE INSERT OR UPDATE ON rebalance_target
FOR EACH ROW
EXECUTE FUNCTION rebalance_target_check_owner();
