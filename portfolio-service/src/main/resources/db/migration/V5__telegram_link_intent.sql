CREATE TABLE telegram_link_intent (
    user_id BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    code_fingerprint VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    chat_id BIGINT,
    proof_fingerprint VARCHAR(64),
    confirmation_fingerprint VARCHAR(64),
    CHECK ((chat_id IS NULL AND proof_fingerprint IS NULL AND confirmation_fingerprint IS NULL)
        OR (chat_id IS NOT NULL AND chat_id > 0 AND proof_fingerprint IS NOT NULL AND confirmation_fingerprint IS NOT NULL))
);

-- The previous single-step codes cannot authorize the new flow.
ALTER TABLE user_settings
    DROP COLUMN telegram_link_code,
    DROP COLUMN telegram_link_code_expires_at;

CREATE TABLE telegram_binding (
    user_id BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    chat_id BIGINT NOT NULL UNIQUE CHECK (chat_id > 0),
    proof_fingerprint VARCHAR(64) NOT NULL,
    generation UUID NOT NULL,
    grant_fingerprint VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE telegram_rate_limit (
    actor VARCHAR(64) PRIMARY KEY,
    window_start BIGINT NOT NULL,
    attempts INTEGER NOT NULL CHECK (attempts > 0)
);
