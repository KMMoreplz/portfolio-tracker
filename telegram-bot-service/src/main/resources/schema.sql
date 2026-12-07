-- Своя маленькая БД telegram-bot-service (H2): только связь чата с пользователем
-- и журнал отправленных напоминаний (чтобы не слать одно и то же повторно).
CREATE TABLE IF NOT EXISTS chat_bindings (
    chat_id        BIGINT       PRIMARY KEY,
    user_id        BIGINT       NOT NULL,
    email          VARCHAR(255),
    token          VARCHAR(4096) NOT NULL,
    alerts_enabled BOOLEAN      NOT NULL DEFAULT TRUE,
    bound_at       TIMESTAMP    NOT NULL
);

CREATE TABLE IF NOT EXISTS sent_notifications (
    chat_id    BIGINT        NOT NULL,
    dedupe_key VARCHAR(128)  NOT NULL,
    sent_at    TIMESTAMP     NOT NULL,
    PRIMARY KEY (chat_id, dedupe_key)
);

CREATE TABLE IF NOT EXISTS pending_links (
    chat_id    BIGINT PRIMARY KEY,
    proof      VARCHAR(43) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_checked TIMESTAMP WITH TIME ZONE
);

CREATE TABLE IF NOT EXISTS payout_event_inbox (
    event_id UUID PRIMARY KEY,
    content_digest VARCHAR(64) NOT NULL
);

CREATE TABLE IF NOT EXISTS payout_candidates (
    owner_id BIGINT NOT NULL,
    effect_id UUID NOT NULL,
    kind VARCHAR(8) NOT NULL CHECK (kind IN ('dividend','coupon')),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (owner_id,effect_id,kind)
);
ALTER TABLE payout_candidates ADD COLUMN IF NOT EXISTS last_checked_at TIMESTAMP WITH TIME ZONE;

CREATE TABLE IF NOT EXISTS payout_delivery_result (
    owner_id BIGINT NOT NULL,
    effect_id UUID NOT NULL,
    kind VARCHAR(8) NOT NULL,
    outcome VARCHAR(12) NOT NULL CHECK(outcome IN ('suppressed','unconfirmed','accepted')),
    PRIMARY KEY(owner_id,effect_id,kind),
    FOREIGN KEY(owner_id,effect_id,kind) REFERENCES payout_candidates(owner_id,effect_id,kind)
);
