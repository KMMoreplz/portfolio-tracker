GRANT SELECT, INSERT ON broker_sync.import_account, broker_sync.import_run, broker_sync.import_page,
    broker_sync.raw_observation, broker_sync.ack_inbox, broker_sync.import_ack TO broker_runtime;
GRANT UPDATE (generation) ON broker_sync.import_account TO broker_runtime;
GRANT UPDATE (outcome) ON broker_sync.import_ack TO broker_runtime;
GRANT UPDATE (checkpoint,last_digest,exhausted,terminal_digest,conflict) ON broker_sync.import_run TO broker_runtime;
GRANT SELECT ON broker_sync.outbox TO broker_runtime;
GRANT INSERT (event_id,topic,partition_key,aggregate_sequence,payload) ON broker_sync.outbox TO broker_runtime;
GRANT UPDATE (attempts,next_attempt_at,published_at,dead_at) ON broker_sync.outbox TO broker_runtime;
