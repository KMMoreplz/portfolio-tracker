CREATE TABLE broker_sync.credential_envelope (
    deposit_id UUID PRIMARY KEY,
    connection_id UUID NOT NULL,
    owner_id BIGINT NOT NULL CHECK (owner_id > 0),
    account_id UUID NOT NULL,
    environment TEXT NOT NULL CHECK (environment IN ('PRODUCTION', 'SANDBOX')),
    generation BIGINT NOT NULL CHECK (generation > 0),
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
    format SMALLINT NOT NULL CHECK (format = 1),
    key_version TEXT NOT NULL CHECK (key_version ~ '^[A-Za-z0-9._-]{1,128}$'),
    wrapped_dek BYTEA NOT NULL CHECK (octet_length(wrapped_dek) > 0),
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    ciphertext BYTEA NOT NULL CHECK (octet_length(ciphertext) > 16),
    UNIQUE (owner_id, account_id, environment, connection_id, generation)
);
