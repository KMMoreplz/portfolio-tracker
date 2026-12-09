GRANT SELECT, INSERT ON broker_sync.import_acquisition, broker_sync.import_acquired_page TO broker_runtime;
GRANT UPDATE (stopped) ON broker_sync.import_acquisition TO broker_runtime;
GRANT UPDATE (suppressed_at) ON broker_sync.outbox TO broker_runtime;
