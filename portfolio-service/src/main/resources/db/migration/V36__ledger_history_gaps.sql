-- The affected slice is knowledge about an unresolved assessment, not an economic posting or date.
ALTER TABLE ledger_broker_decision
    ADD COLUMN gap_currency text,
    ADD COLUMN gap_instrument_id bigint REFERENCES securities(id),
    ADD COLUMN gap_from date,
    ADD COLUMN candidate_operations uuid[] NOT NULL DEFAULT '{}',
    ADD COLUMN resolves_gap_id uuid,
    ADD CONSTRAINT ledger_decision_journal_id_unique UNIQUE (ledger_id, id),
    ADD CONSTRAINT ledger_decision_gap_resolution_target FOREIGN KEY (ledger_id, resolves_gap_id)
        REFERENCES ledger_broker_decision (ledger_id, id),
    ADD CONSTRAINT ledger_decision_gap_shape CHECK (
        (num_nonnulls(gap_currency, gap_instrument_id) = 1 AND operation_id IS NULL
            AND status IN ('UNSUPPORTED', 'PARTIAL', 'CONFLICT') AND resolves_gap_id IS NULL
            AND (gap_currency IS NULL OR gap_currency ~ '^[A-Z]{3}$')
            AND (cardinality(candidate_operations) = 0 OR status = 'CONFLICT')
            AND array_position(candidate_operations, NULL) IS NULL)
        OR (gap_currency IS NULL AND gap_instrument_id IS NULL AND gap_from IS NULL
            AND cardinality(candidate_operations) = 0
            AND (resolves_gap_id IS NULL OR (status = 'CONFIRMED' AND resolves_gap_id <> id)))
    );

CREATE UNIQUE INDEX ledger_decision_gap_resolved_once ON ledger_broker_decision (resolves_gap_id)
    WHERE resolves_gap_id IS NOT NULL;
CREATE INDEX ledger_decision_gap_currency ON ledger_broker_decision (ledger_id, gap_currency, gap_from)
    WHERE gap_currency IS NOT NULL;
CREATE INDEX ledger_decision_gap_instrument ON ledger_broker_decision (ledger_id, gap_instrument_id, gap_from)
    WHERE gap_instrument_id IS NOT NULL;

CREATE FUNCTION ledger_check_history_gap_journal()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    valid boolean;
BEGIN
    IF cardinality(NEW.candidate_operations) > 0 THEN
        EXECUTE pg_catalog.format('SELECT count(*) = cardinality($2) FROM %I.ledger_operation
            WHERE ledger_id = $1 AND id = ANY($2)', TG_TABLE_SCHEMA)
            INTO valid USING NEW.ledger_id, NEW.candidate_operations;
        IF NOT valid THEN
            RAISE EXCEPTION 'Candidate operations must be distinct and belong to this journal'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_decision_gap_candidates';
        END IF;
    END IF;
    IF NEW.resolves_gap_id IS NOT NULL THEN
        EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %I.ledger_broker_decision
            WHERE ledger_id = $1 AND id = $2 AND (gap_currency IS NOT NULL OR gap_instrument_id IS NOT NULL))', TG_TABLE_SCHEMA)
            INTO valid USING NEW.ledger_id, NEW.resolves_gap_id;
        IF NOT valid THEN
            RAISE EXCEPTION 'Resolution must identify a scoped unresolved assessment on this journal'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_decision_gap_resolution_target';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_check_history_gap_journal AFTER INSERT ON ledger_broker_decision
    FOR EACH ROW WHEN (cardinality(NEW.candidate_operations) > 0 OR NEW.resolves_gap_id IS NOT NULL)
    EXECUTE FUNCTION ledger_check_history_gap_journal();
