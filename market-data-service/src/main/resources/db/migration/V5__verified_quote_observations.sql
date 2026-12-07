-- У старых строк quoted_at мог быть взят с часов сервиса. Не считать их проверенным fallback.
ALTER TABLE price_quotes
    ADD COLUMN market_time_verified BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN refresh_observation BOOLEAN NOT NULL DEFAULT FALSE;

CREATE UNIQUE INDEX price_quotes_verified_observation_idx
    ON price_quotes (ticker, quoted_at, source, currency, price, refresh_observation)
    WHERE market_time_verified;
