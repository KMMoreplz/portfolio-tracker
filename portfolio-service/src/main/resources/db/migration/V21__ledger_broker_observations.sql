ALTER TABLE ledger_account DROP CONSTRAINT ledger_account_mode_check,
    ADD CONSTRAINT ledger_account_mode_check CHECK (mode IN ('MANUAL', 'BROKER'));

-- A transport ID is not a ledger ID. The trusted binding path establishes scopes and account references.
CREATE TABLE ledger_broker_scope (
    ledger_id UUID PRIMARY KEY REFERENCES account_ledger (id),
    broker TEXT NOT NULL CHECK (btrim(broker) <> ''),
    environment TEXT NOT NULL CHECK (environment IN ('SANDBOX', 'PRODUCTION'))
);

CREATE FUNCTION ledger_check_broker_scope_account()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    account_mode text;
BEGIN
    EXECUTE pg_catalog.format('SELECT a.mode FROM %1$I.account_ledger l
        JOIN %1$I.ledger_account a ON a.id = l.account_id WHERE l.id = $1', TG_TABLE_SCHEMA)
        INTO account_mode USING NEW.ledger_id;
    IF account_mode IS DISTINCT FROM 'BROKER' THEN
        RAISE EXCEPTION 'A broker scope requires a broker account'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_broker_scope_account';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_broker_scope_account BEFORE INSERT ON ledger_broker_scope
    FOR EACH ROW EXECUTE FUNCTION ledger_check_broker_scope_account();

CREATE TABLE ledger_broker_account_ref (
    ledger_id UUID NOT NULL REFERENCES ledger_broker_scope (ledger_id),
    external_account_ref TEXT NOT NULL CHECK (btrim(external_account_ref) <> ''),
    PRIMARY KEY (ledger_id, external_account_ref)
);

-- Evidence only. No observation or external claim creates an operation or changes cash by itself.
CREATE TABLE ledger_broker_observation (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL,
    external_account_ref TEXT NOT NULL,
    source_method TEXT NOT NULL CHECK (btrim(source_method) <> ''),
    request_context TEXT NOT NULL CHECK (btrim(request_context) <> ''),
    received_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
    source_status TEXT,
    source_time_text TEXT,
    payload_format TEXT NOT NULL CHECK (btrim(payload_format) <> ''),
    payload BYTEA NOT NULL CHECK (octet_length(payload) > 0),
    original_payment_currency TEXT CHECK (btrim(original_payment_currency) <> ''),
    original_payment_text TEXT CHECK (original_payment_text ~ '^-?(0|[1-9][0-9]*)([.][0-9]+)?$'),
    CHECK ((original_payment_text IS NULL) = (original_payment_currency IS NULL)),
    FOREIGN KEY (ledger_id, external_account_ref) REFERENCES ledger_broker_account_ref (ledger_id, external_account_ref)
);

CREATE INDEX ledger_broker_observation_by_journal ON ledger_broker_observation (ledger_id, received_at, id);

CREATE TABLE ledger_observation_external_ref (
    observation_id UUID NOT NULL REFERENCES ledger_broker_observation (id),
    id_role TEXT NOT NULL CHECK (btrim(id_role) <> ''),
    external_id TEXT NOT NULL CHECK (btrim(external_id) <> ''),
    PRIMARY KEY (observation_id, id_role, external_id)
);
