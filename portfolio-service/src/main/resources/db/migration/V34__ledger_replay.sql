CREATE TABLE ledger_manual_operation_revision (
    id UUID PRIMARY KEY,
    ledger_id UUID NOT NULL REFERENCES account_ledger (id),
    root_id UUID NOT NULL REFERENCES ledger_operation (id),
    previous_id UUID NOT NULL REFERENCES ledger_operation (id),
    replacement_id UUID UNIQUE REFERENCES ledger_operation (id),
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 1000),
    recorded_by BIGINT NOT NULL REFERENCES users (id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
    CONSTRAINT ledger_manual_revision_no_fork UNIQUE (previous_id),
    CHECK (id <> root_id),
    CHECK (replacement_id IS NULL OR (replacement_id <> previous_id AND replacement_id <> root_id))
);
CREATE INDEX ledger_manual_revision_chain ON ledger_manual_operation_revision (ledger_id, root_id);

CREATE VIEW ledger_replay_operation WITH (security_invoker = true) AS
SELECT o.* FROM ledger_operation o
WHERE NOT EXISTS (SELECT 1 FROM ledger_manual_operation_revision r WHERE r.previous_id = o.id);

CREATE FUNCTION ledger_check_manual_revision()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    valid_root boolean;
    valid_predecessor boolean;
    valid_replacement boolean;
BEGIN
    EXECUTE pg_catalog.format('INSERT INTO %I.ledger_trade_write_guard (ledger_id) VALUES ($1)
        ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
        TG_TABLE_SCHEMA) USING NEW.ledger_id;
    EXECUTE pg_catalog.format('SELECT EXISTS (
        SELECT 1 FROM %1$I.ledger_operation o JOIN %1$I.account_ledger l ON l.id = o.ledger_id
        JOIN %1$I.ledger_account a ON a.id = l.account_id
        WHERE o.id = $1 AND o.ledger_id = $2 AND a.owner_id = $3 AND a.mode = ''MANUAL''
            AND o.source = ''MANUAL'' AND o.kind IN (''BUY'', ''SELL'')
            AND NOT EXISTS (SELECT 1 FROM %1$I.ledger_manual_operation_revision WHERE replacement_id = o.id))',
        TG_TABLE_SCHEMA) INTO valid_root USING NEW.root_id, NEW.ledger_id, NEW.recorded_by;
    EXECUTE pg_catalog.format('SELECT ($1 = $2 OR EXISTS (
        SELECT 1 FROM %1$I.ledger_manual_operation_revision WHERE root_id = $1 AND replacement_id = $2))
        AND NOT EXISTS (SELECT 1 FROM %1$I.ledger_active_position_adjustment WHERE target_id = $2)',
        TG_TABLE_SCHEMA) INTO valid_predecessor USING NEW.root_id, NEW.previous_id;
    EXECUTE pg_catalog.format('SELECT $3 IS NULL OR EXISTS (
        SELECT 1 FROM %1$I.ledger_operation o JOIN %1$I.ledger_operation r ON r.id = $1
        JOIN %1$I.ledger_instrument_movement om ON om.operation_id = o.id
        JOIN %1$I.ledger_instrument_movement rm ON rm.operation_id = r.id
        WHERE o.id = $3 AND o.ledger_id = $2 AND o.kind = r.kind AND o.source = ''MANUAL''
            AND om.instrument_id = rm.instrument_id
            AND NOT EXISTS (SELECT 1 FROM %1$I.ledger_manual_operation_revision WHERE root_id = o.id))',
        TG_TABLE_SCHEMA) INTO valid_replacement USING NEW.root_id, NEW.ledger_id, NEW.replacement_id;
    IF NOT (valid_root AND valid_predecessor AND valid_replacement) THEN
        RAISE EXCEPTION 'A revision requires an owned manual trade and a matching predecessor'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_manual_revision_matches_trade';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_manual_revision_matches_trade BEFORE INSERT ON ledger_manual_operation_revision
    FOR EACH ROW EXECUTE FUNCTION ledger_check_manual_revision();

CREATE TABLE ledger_effect_time (
    operation_id UUID NOT NULL,
    component TEXT NOT NULL,
    time_role TEXT NOT NULL,
    granularity TEXT NOT NULL CHECK (granularity IN ('DATE_ONLY', 'SECOND', 'MILLISECOND', 'MICROSECOND', 'NANOSECOND')),
    original_text TEXT NOT NULL CHECK (length(btrim(original_text)) BETWEEN 1 AND 1000),
    comparison_clock TEXT CHECK (length(btrim(comparison_clock)) BETWEEN 1 AND 1000),
    basis TEXT NOT NULL CHECK (length(btrim(basis)) BETWEEN 1 AND 1000),
    effect_day DATE,
    report_zone TEXT NOT NULL DEFAULT 'Europe/Moscow' CHECK (report_zone = 'Europe/Moscow'),
    zone_rules_version TEXT CHECK (btrim(zone_rules_version) <> ''),
    PRIMARY KEY (operation_id, component),
    FOREIGN KEY (operation_id, component) REFERENCES ledger_component_origin (operation_id, component),
    CHECK ((component, time_role) IN (('INSTRUMENT', 'EXECUTION'), ('CASH', 'CASH_BOOKING'), ('FEE', 'FEE_BOOKING'))),
    CHECK (granularity <> 'DATE_ONLY' OR comparison_clock IS NULL),
    CHECK (effect_day IS NOT NULL OR granularity = 'DATE_ONLY'),
    CHECK ((effect_day IS NULL) = (zone_rules_version IS NULL))
);

CREATE FUNCTION ledger_check_effect_time()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    observed text;
    booked date;
BEGIN
    EXECUTE pg_catalog.format('SELECT s.source_time_text FROM %1$I.ledger_component_origin o
        JOIN %1$I.ledger_broker_observation s ON s.id = o.observation_id
        WHERE o.operation_id = $1 AND o.component = $2', TG_TABLE_SCHEMA)
        INTO observed USING NEW.operation_id, NEW.component;
    EXECUTE pg_catalog.format('SELECT CASE $2 WHEN ''INSTRUMENT'' THEN m.trade_date
        WHEN ''CASH'' THEN c.cash_date WHEN ''FEE'' THEN f.cash_date END
        FROM %1$I.ledger_operation o LEFT JOIN %1$I.ledger_instrument_movement m ON m.operation_id = o.id
        LEFT JOIN %1$I.ledger_cash_movement c ON c.operation_id = o.id
        LEFT JOIN %1$I.ledger_fee f ON f.operation_id = o.id WHERE o.id = $1', TG_TABLE_SCHEMA)
        INTO booked USING NEW.operation_id, NEW.component;
    IF observed IS DISTINCT FROM NEW.original_text OR booked IS NULL
        OR (NEW.granularity = 'DATE_ONLY' AND NEW.original_text <> to_char(booked, 'YYYY-MM-DD'))
        OR (NEW.effect_day IS NOT NULL AND booked <> NEW.effect_day) THEN
        RAISE EXCEPTION 'Time proof must match its observation and the booked component day'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_effect_time_matches_observation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_effect_time_matches_observation BEFORE INSERT ON ledger_effect_time
    FOR EACH ROW EXECUTE FUNCTION ledger_check_effect_time();

CREATE TABLE ledger_broker_cancellation (
    decision_id UUID PRIMARY KEY REFERENCES ledger_broker_decision (id),
    operation_id UUID NOT NULL REFERENCES ledger_operation (id),
    component TEXT CHECK (component IN ('INSTRUMENT', 'CASH', 'FEE')),
    target_observation_id UUID REFERENCES ledger_broker_observation (id),
    CHECK ((component IS NULL) = (target_observation_id IS NULL)),
    FOREIGN KEY (operation_id, component) REFERENCES ledger_component_origin (operation_id, component)
);
CREATE INDEX ledger_broker_cancellation_target ON ledger_broker_cancellation (operation_id, component);

CREATE FUNCTION ledger_check_broker_cancellation()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    valid boolean;
BEGIN
    EXECUTE pg_catalog.format('SELECT EXISTS (SELECT 1 FROM %1$I.ledger_broker_decision d
        JOIN %1$I.ledger_operation o ON o.id = d.operation_id
        JOIN %1$I.ledger_broker_observation s ON s.id = d.observation_id
        WHERE d.id = $1 AND d.operation_id = $2 AND d.status = ''CONFIRMED'' AND d.conflicting_component IS NULL
            AND o.source = ''BROKER'' AND btrim(s.source_status) <> ''''
            AND EXISTS (SELECT 1 FROM %1$I.ledger_component_origin prior WHERE prior.operation_id = o.id)
            AND NOT EXISTS (SELECT 1 FROM %1$I.ledger_component_origin prior
                WHERE prior.operation_id = o.id AND prior.observation_id = s.id)
            AND (($3 IS NULL AND EXISTS (SELECT 1 FROM %1$I.ledger_external_link now_link
                JOIN %1$I.ledger_external_link old_link USING (id_role, external_id)
                JOIN %1$I.ledger_broker_decision od ON od.id = old_link.decision_id
                WHERE now_link.decision_id = d.id AND now_link.id_role = ''ORDER'' AND od.operation_id = o.id
                    AND od.application_sha256 IS NOT NULL))
                OR ($3 IS NOT NULL AND EXISTS (SELECT 1 FROM %1$I.ledger_component_origin prior WHERE prior.operation_id = o.id
                    AND prior.component = $3 AND prior.observation_id = $4
                    AND ($3 <> ''CASH'' OR o.kind <> ''BOND_PRINCIPAL_CREDIT'')))))', TG_TABLE_SCHEMA)
        INTO valid USING NEW.decision_id, NEW.operation_id, NEW.component, NEW.target_observation_id;
    IF NOT valid THEN
        RAISE EXCEPTION 'Cancellation needs a new status observation and the proven target origin'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_broker_cancellation_matches_evidence';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_broker_cancellation_matches_evidence BEFORE INSERT ON ledger_broker_cancellation
    FOR EACH ROW EXECUTE FUNCTION ledger_check_broker_cancellation();

CREATE VIEW ledger_replay_monetary_component WITH (security_invoker = true) AS
SELECT m.*, t.operation_id IS NOT NULL AND t.effect_day IS NULL AS undated, d.disputed
FROM ledger_monetary_component m JOIN ledger_replay_operation o ON o.id = m.operation_id
LEFT JOIN ledger_effect_time t ON t.operation_id = m.operation_id AND t.component = m.component
CROSS JOIN LATERAL (SELECT EXISTS (SELECT 1 FROM ledger_broker_decision r
    WHERE r.operation_id = m.operation_id AND r.conflicting_component = m.component) AS disputed) d
-- A canceled-and-disputed component supplies a conflict marker, never a resolved amount.
WHERE d.disputed OR NOT EXISTS (SELECT 1 FROM ledger_broker_cancellation r
    WHERE r.operation_id = m.operation_id AND r.component = m.component);

-- Unchanged physical trade rows still guard when an opening may first be added. This view only changes applicable position facts.
CREATE OR REPLACE VIEW ledger_position_fact WITH (security_invoker = true) AS
SELECT o.ledger_id, m.instrument_id, o.id AS target_id, m.trade_date AS effective_date,
    m.quantity, false AS bond, 'INSTRUMENT' AS component
FROM ledger_instrument_movement m JOIN ledger_replay_operation o ON o.id = m.operation_id
JOIN ledger_cash_movement c ON c.operation_id = o.id
WHERE o.kind IN ('BUY', 'SELL') AND NOT EXISTS (SELECT 1 FROM ledger_effect_time t
    WHERE t.operation_id = o.id AND t.component = 'INSTRUMENT' AND t.effect_day IS NULL)
AND NOT EXISTS (SELECT 1 FROM ledger_broker_cancellation r
    WHERE r.operation_id = o.id AND r.component = 'INSTRUMENT')
UNION ALL
SELECT o.ledger_id, b.instrument_id, o.id, b.effective_date, b.quantity_delta, true, 'BOND_EVENT'
FROM ledger_bond_event b JOIN ledger_operation o ON o.id = b.operation_id
WHERE b.event_kind IN ('BUY', 'SELL')
UNION ALL
SELECT ledger_id, instrument_id, id, as_of, quantity, bond, 'OPENING' FROM ledger_position_opening;
