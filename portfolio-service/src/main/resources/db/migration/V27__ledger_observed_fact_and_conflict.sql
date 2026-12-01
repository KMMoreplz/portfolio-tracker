ALTER TABLE ledger_broker_decision
    ADD COLUMN application_sha256 TEXT CHECK (application_sha256 IS NULL
        OR (application_sha256 ~ '^[0-9a-f]{64}$' AND status = 'CONFIRMED')),
    ADD COLUMN conflicting_component TEXT,
    ADD CONSTRAINT ledger_decision_conflict_target CHECK (
        (conflicting_component IS NOT NULL) = (status = 'CONFLICT' AND operation_id IS NOT NULL)),
    ADD CONSTRAINT ledger_decision_conflict_targets_origin FOREIGN KEY (operation_id, conflicting_component)
        REFERENCES ledger_component_origin (operation_id, component);

CREATE UNIQUE INDEX ledger_broker_application_once ON ledger_broker_decision (ledger_id, application_sha256)
    WHERE application_sha256 IS NOT NULL;
CREATE INDEX ledger_broker_conflict_by_component ON ledger_broker_decision (operation_id, conflicting_component)
    WHERE conflicting_component IS NOT NULL;

-- A direct copy of the same scoped source field cannot establish the same component of another operation.
CREATE UNIQUE INDEX ledger_observed_component_once ON ledger_component_origin (ledger_id, observation_id, component, source_field)
    WHERE mode = 'OBSERVED';

-- Included components retain their provenance but do not add another cash effect.
CREATE VIEW ledger_monetary_component WITH (security_invoker = true) AS
SELECT operation_id, 'CASH' AS component, currency, amount, cash_date, true AS cash_effect FROM ledger_cash_movement
UNION ALL SELECT operation_id, 'FEE', currency, amount, cash_date, treatment = 'SEPARATE' FROM ledger_fee
UNION ALL SELECT operation_id, 'DIVIDEND_TAX', currency, amount, cash_date, treatment = 'SEPARATE' FROM ledger_dividend_tax
UNION ALL SELECT operation_id, 'ACCRUED_INTEREST', currency, amount, cash_date, treatment = 'SEPARATE'
    FROM ledger_bond_accrued_interest
UNION ALL SELECT operation_id, 'FX_DEBIT', debit_currency, debit_amount, debit_date, true FROM ledger_fx_exchange
UNION ALL SELECT operation_id, 'FX_CREDIT', credit_currency, credit_amount, credit_date, true FROM ledger_fx_exchange;

CREATE FUNCTION ledger_check_observed_payment_copy()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    matches boolean;
BEGIN
    IF NEW.mode = 'OBSERVED' AND NEW.source_field = 'payment' THEN
        EXECUTE pg_catalog.format('SELECT s.original_payment_currency = m.currency
            AND s.original_payment_text::numeric = m.amount
            FROM %1$I.ledger_broker_observation s JOIN %1$I.ledger_monetary_component m
                ON m.operation_id = $1 AND m.component = $2
            WHERE s.id = $3 AND s.ledger_id = $4', TG_TABLE_SCHEMA)
            INTO matches USING NEW.operation_id, NEW.component, NEW.observation_id, NEW.ledger_id;
        IF matches IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'A direct copy of observed payment must match the source amount and currency'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_observed_payment_matches_fact';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_observed_payment_matches_fact AFTER INSERT ON ledger_component_origin
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_observed_payment_copy();
