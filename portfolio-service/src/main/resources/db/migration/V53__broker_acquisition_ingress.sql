-- Identify runs requiring the E5.3 authority check without changing the E4 Kafka envelope.
CREATE TABLE broker_acquisition_ingress (
    run_id UUID PRIMARY KEY REFERENCES broker_import_run_identity(run_id)
);
