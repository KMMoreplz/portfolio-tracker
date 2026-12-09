-- Provision once on the separate authority database, never on a restored portfolio/broker database.
CREATE SCHEMA broker_authority;
CREATE TABLE broker_authority.connection (
    account_id UUID PRIMARY KEY,
    owner_id BIGINT NOT NULL CHECK (owner_id > 0),
    environment TEXT NOT NULL CHECK (environment IN ('PRODUCTION', 'SANDBOX')),
    connection_id UUID NOT NULL UNIQUE,
    deposit_id UUID NOT NULL UNIQUE,
    session_ref UUID NOT NULL,
    generation BIGINT NOT NULL CHECK (generation > 0),
    state TEXT NOT NULL CHECK (state IN ('PENDING','RESERVED','STORED','ACTIVE','REVOKED')),
    expires_at TIMESTAMPTZ NOT NULL,
    external_ref TEXT,
    probe_ref TEXT,
    CHECK (state <> 'ACTIVE' OR (external_ref IS NOT NULL AND btrim(external_ref) <> ''))
);
CREATE TABLE broker_authority.read_grant (
    run_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES broker_authority.connection(account_id),
    generation BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

-- Inserted by the trusted continuity verifier, not by the browser or portfolio runtime.
CREATE TABLE broker_authority.continuity_evidence (
    deposit_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES broker_authority.connection(account_id),
    generation BIGINT NOT NULL,
    external_ref TEXT NOT NULL CHECK (btrim(external_ref) <> ''),
    evidence_ref UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
