#!/usr/bin/env bash
# Runs only for a fresh PGDATA. A previously initialized database is never adopted.
e14_bootstrap() (
    set -eu
    names=(POSTGRES_PASSWORD PORTFOLIO_RUNTIME_PASSWORD PORTFOLIO_MIGRATOR_PASSWORD MARKET_RUNTIME_PASSWORD MARKET_MIGRATOR_PASSWORD)
    for ((i=0; i<${#names[@]}; i++)); do
        name=${names[i]}
        if [[ -z ${!name:-} || ${!name} != *[![:space:]]* ]]; then
            printf '%s: required and must not be blank\n' "$name" >&2; exit 1
        fi
        for ((j=0; j<i; j++)); do
            other=${names[j]}
            if [[ ${!name} == "${!other}" ]]; then
                printf '%s: must differ from other database credentials\n' "$name" >&2; exit 1
            fi
        done
    done
    psql --no-psqlrc -X -q -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
\getenv db POSTGRES_DB
\getenv pr PORTFOLIO_RUNTIME_PASSWORD
\getenv pm PORTFOLIO_MIGRATOR_PASSWORD
\getenv mr MARKET_RUNTIME_PASSWORD
\getenv mm MARKET_MIGRATOR_PASSWORD
BEGIN;
SET LOCAL log_statement = 'none';
SET LOCAL log_min_error_statement = 'panic';
CREATE ROLE portfolio_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'pr';
CREATE ROLE portfolio_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'pm';
CREATE ROLE market_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'mr';
CREATE ROLE market_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'mm';
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
-- The official cluster also creates postgres/template1. They are not app databases.
REVOKE CONNECT, TEMPORARY ON DATABASE postgres, template1 FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO portfolio_runtime, portfolio_migrator, market_runtime, market_migrator;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO portfolio_migrator;
CREATE SCHEMA market_data AUTHORIZATION market_migrator;
GRANT USAGE ON SCHEMA public TO portfolio_runtime, market_runtime;
GRANT USAGE ON SCHEMA market_data TO market_runtime;
ALTER ROLE portfolio_runtime IN DATABASE :"db" SET search_path = public;
ALTER ROLE portfolio_migrator IN DATABASE :"db" SET search_path = public;
ALTER ROLE market_runtime IN DATABASE :"db" SET search_path = market_data;
ALTER ROLE market_migrator IN DATABASE :"db" SET search_path = market_data;
COMMIT;
SQL
)
e14_bootstrap
