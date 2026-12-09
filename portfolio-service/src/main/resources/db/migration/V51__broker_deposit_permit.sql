CREATE TABLE broker_deposit_permit (
    deposit_id UUID PRIMARY KEY,
    connection_id UUID NOT NULL,
    owner_id BIGINT NOT NULL REFERENCES users (id),
    account_id UUID NOT NULL,
    environment TEXT NOT NULL CHECK (environment IN ('PRODUCTION', 'SANDBOX')),
    generation BIGINT NOT NULL CHECK (generation > 0),
    session_ref UUID NOT NULL,
    permit_digest BYTEA NOT NULL UNIQUE CHECK (octet_length(permit_digest) = 32),
    proof_digest BYTEA NOT NULL CHECK (octet_length(proof_digest) = 32),
    expires_at TIMESTAMPTZ NOT NULL,
    reserved_at TIMESTAMPTZ,
    CHECK (reserved_at IS NULL OR reserved_at < expires_at)
);
