CREATE ROLE broker_runtime NOLOGIN;
CREATE SCHEMA broker_sync;
GRANT USAGE ON SCHEMA broker_sync TO broker_runtime;
