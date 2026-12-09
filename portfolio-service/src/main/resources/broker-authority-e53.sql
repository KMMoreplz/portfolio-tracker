-- Next migration on the separate authority database, after broker-authority.sql.
CREATE TABLE broker_authority.import_grant (
    run_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES broker_authority.connection(account_id),
    attempt BIGINT NOT NULL CHECK (attempt BETWEEN 1 AND 2147483647),
    credential_generation BIGINT NOT NULL CHECK (credential_generation > 0),
    context_digest TEXT NOT NULL CHECK (context_digest ~ '^[0-9a-f]{64}$'),
    command TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    UNIQUE (account_id,attempt)
);
