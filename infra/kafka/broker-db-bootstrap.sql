-- Run once on a dedicated, empty broker PostgreSQL database as its provisioning administrator.
-- Set the psql variables runtime_password and migrator_password from a secret manager.
BEGIN;
SET LOCAL log_statement = 'none';
SET LOCAL log_min_error_statement = 'panic';
CREATE ROLE broker_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'runtime_password';
CREATE ROLE broker_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'migrator_password';
SELECT current_database() AS database_name \gset
REVOKE ALL ON DATABASE :"database_name" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"database_name" TO broker_runtime,broker_migrator;
-- V1 issues CREATE SCHEMA IF NOT EXISTS; PostgreSQL checks the database CREATE privilege even when it exists.
GRANT CREATE ON DATABASE :"database_name" TO broker_migrator;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA broker_sync AUTHORIZATION broker_migrator;
GRANT USAGE ON SCHEMA broker_sync TO broker_runtime;
COMMIT;
