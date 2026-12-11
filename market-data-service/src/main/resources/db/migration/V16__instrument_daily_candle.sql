CREATE TABLE IF NOT EXISTS market_data.instrument_daily_candle (
    listing_key TEXT NOT NULL,
    trade_date DATE NOT NULL,
    source VARCHAR(32) NOT NULL,
    ticker VARCHAR(32) NOT NULL,
    isin VARCHAR(12),
    external_id VARCHAR(80) NOT NULL,
    instrument_uid VARCHAR(80),
    figi VARCHAR(32),
    trading_class VARCHAR(32) NOT NULL,
    instrument_kind VARCHAR(16) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    open_price NUMERIC(24, 9),
    high_price NUMERIC(24, 9),
    low_price NUMERIC(24, 9),
    close_price NUMERIC(24, 9),
    volume BIGINT,
    bond_clean_percent NUMERIC(24, 9),
    bond_nominal NUMERIC(24, 9),
    bond_accrued NUMERIC(24, 9),
    bond_market_date DATE,
    observed_at TIMESTAMPTZ,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (listing_key, trade_date)
);

CREATE TABLE IF NOT EXISTS market_data.instrument_history_coverage (
    listing_key TEXT NOT NULL,
    covered_from DATE NOT NULL,
    covered_through DATE NOT NULL,
    verified_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (listing_key, covered_from, covered_through)
);
