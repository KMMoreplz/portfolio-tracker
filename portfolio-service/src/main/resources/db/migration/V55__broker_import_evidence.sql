-- Private, authenticated evidence transfer. This association is not a posting decision.
CREATE TABLE broker_import_evidence (
    run_id UUID NOT NULL,
    sequence INTEGER NOT NULL,
    source_observation_id UUID NOT NULL,
    observation_id UUID NOT NULL UNIQUE REFERENCES ledger_broker_observation(id),
    PRIMARY KEY (run_id,sequence,source_observation_id),
    FOREIGN KEY (run_id,sequence) REFERENCES broker_import_page(run_id,sequence)
);
