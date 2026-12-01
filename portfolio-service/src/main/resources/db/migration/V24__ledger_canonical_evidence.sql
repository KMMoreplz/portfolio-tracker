ALTER TABLE ledger_operation DROP CONSTRAINT ledger_operation_source_check,
    ADD CONSTRAINT ledger_operation_source_check CHECK (source IN ('MANUAL', 'BROKER')),
    ADD CONSTRAINT ledger_operation_journal_id_unique UNIQUE (ledger_id, id);
ALTER TABLE ledger_broker_observation ADD CONSTRAINT ledger_observation_journal_id_unique UNIQUE (ledger_id, id);

CREATE TABLE ledger_broker_decision (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL,
    observation_id UUID NOT NULL,
    operation_id UUID,
    status TEXT NOT NULL CHECK (status IN ('CONFIRMED', 'PARTIAL', 'CONFLICT', 'UNSUPPORTED')),
    basis TEXT NOT NULL CHECK (btrim(basis) <> ''),
    request_sha256 TEXT NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    decided_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
    CHECK (status <> 'CONFIRMED' OR operation_id IS NOT NULL),
    UNIQUE (id, observation_id),
    FOREIGN KEY (ledger_id, observation_id) REFERENCES ledger_broker_observation (ledger_id, id),
    FOREIGN KEY (ledger_id, operation_id) REFERENCES ledger_operation (ledger_id, id)
);
CREATE INDEX ledger_broker_decision_by_operation ON ledger_broker_decision (operation_id, decided_at, id);

-- A link is a scoped, evidenced decision about one asserted external identifier, not a global alias.
CREATE TABLE ledger_external_link (
    decision_id UUID NOT NULL,
    observation_id UUID NOT NULL,
    id_role TEXT NOT NULL,
    external_id TEXT NOT NULL,
    PRIMARY KEY (decision_id, id_role, external_id),
    FOREIGN KEY (decision_id, observation_id) REFERENCES ledger_broker_decision (id, observation_id),
    FOREIGN KEY (observation_id, id_role, external_id)
        REFERENCES ledger_observation_external_ref (observation_id, id_role, external_id)
);

CREATE TABLE ledger_component_origin (
    ledger_id UUID NOT NULL,
    operation_id UUID NOT NULL,
    component TEXT NOT NULL CHECK (component IN ('CASH', 'INSTRUMENT', 'FEE', 'DIVIDEND_TAX', 'ACCRUED_INTEREST',
        'FX_DEBIT', 'FX_CREDIT', 'BOND_EVENT')),
    observation_id UUID NOT NULL,
    mode TEXT NOT NULL CHECK (mode IN ('OBSERVED', 'DERIVED')),
    source_field TEXT NOT NULL CHECK (btrim(source_field) <> ''),
    rule_version TEXT CHECK (btrim(rule_version) <> ''),
    inputs TEXT CHECK (btrim(inputs) <> ''),
    CHECK ((mode = 'DERIVED' AND rule_version IS NOT NULL AND inputs IS NOT NULL)
        OR (mode = 'OBSERVED' AND rule_version IS NULL AND inputs IS NULL)),
    PRIMARY KEY (operation_id, component),
    FOREIGN KEY (ledger_id, operation_id) REFERENCES ledger_operation (ledger_id, id),
    FOREIGN KEY (ledger_id, observation_id) REFERENCES ledger_broker_observation (ledger_id, id)
);

CREATE FUNCTION ledger_check_operation_source()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    account_mode text;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.mode FROM %1$I.account_ledger l
        JOIN %1$I.ledger_account a ON a.id = l.account_id WHERE l.id = $1', TG_TABLE_SCHEMA)
        INTO account_mode USING NEW.ledger_id;
    IF account_mode IS DISTINCT FROM NEW.source THEN
        RAISE EXCEPTION 'Operation source must match its account mode'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_operation_matches_source';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER ledger_operation_matches_source BEFORE INSERT ON ledger_operation
    FOR EACH ROW EXECUTE FUNCTION ledger_check_operation_source();

CREATE FUNCTION ledger_check_canonical_evidence()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    expected text[];
    supplied text[];
    accepted boolean;
BEGIN
    IF NEW.source <> 'BROKER' THEN RETURN NEW; END IF;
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
    TG_TABLE_SCHEMA) INTO expected, supplied, accepted USING NEW.id;
    IF NOT accepted OR cardinality(expected) = 0 OR expected IS DISTINCT FROM supplied THEN
        RAISE EXCEPTION 'A broker operation requires a confirmed decision and provenance for each recorded component'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_operation_requires_evidence';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER ledger_operation_requires_evidence AFTER INSERT ON ledger_operation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_canonical_evidence();
