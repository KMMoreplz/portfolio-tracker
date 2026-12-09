GRANT SELECT, INSERT ON broker_sync.credential_envelope TO broker_runtime;
GRANT UPDATE (key_version, wrapped_dek, revision) ON broker_sync.credential_envelope TO broker_runtime;
