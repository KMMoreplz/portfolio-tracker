-- До E3.3 котировка не содержала доказанной идентичности и единицы цены.
ALTER TABLE price_quotes
    ADD COLUMN instrument_id VARCHAR(80),
    ADD COLUMN instrument_uid VARCHAR(80),
    ADD COLUMN instrument_figi VARCHAR(32),
    ADD COLUMN instrument_isin VARCHAR(12),
    ADD COLUMN trading_class VARCHAR(32),
    ADD COLUMN instrument_kind VARCHAR(8),
    ADD COLUMN bond_clean_percent NUMERIC(21,9),
    ADD COLUMN bond_nominal NUMERIC(21,9),
    ADD COLUMN bond_accrued NUMERIC(21,9),
    ADD COLUMN bond_market_date DATE,
    ADD CONSTRAINT price_quotes_identity_shape CHECK (
        (instrument_id IS NULL AND instrument_kind IS NULL AND trading_class IS NULL
          AND bond_clean_percent IS NULL AND bond_nominal IS NULL AND bond_accrued IS NULL AND bond_market_date IS NULL)
        OR (instrument_id IS NOT NULL AND trading_class IS NOT NULL AND instrument_kind IS NOT NULL AND (
            (instrument_kind IN ('share', 'etf') AND bond_clean_percent IS NULL AND bond_nominal IS NULL
              AND bond_accrued IS NULL AND bond_market_date IS NULL)
            OR (instrument_kind = 'bond' AND instrument_isin IS NOT NULL
              AND bond_clean_percent IS NOT NULL AND bond_clean_percent > 0
              AND bond_nominal IS NOT NULL AND bond_nominal > 0 AND bond_accrued IS NOT NULL AND bond_accrued >= 0
              AND bond_market_date IS NOT NULL)
        ))
    );

DROP INDEX price_quotes_verified_observation_idx;
CREATE UNIQUE INDEX price_quotes_identified_observation_idx ON price_quotes
    (ticker, quoted_at, source, currency, price, refresh_observation, instrument_id, instrument_isin,
     trading_class, instrument_kind, bond_clean_percent, bond_nominal, bond_accrued, bond_market_date)
    NULLS NOT DISTINCT WHERE market_time_verified AND instrument_id IS NOT NULL;
