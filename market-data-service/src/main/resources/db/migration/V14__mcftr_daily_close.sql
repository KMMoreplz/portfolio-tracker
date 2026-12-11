CREATE TABLE market_data.mcftr_daily_close (
    trade_date DATE PRIMARY KEY,
    close_points NUMERIC NOT NULL CHECK (close_points > 0),
    board_id VARCHAR(16) NOT NULL CHECK (board_id = 'RTSI'),
    currency_id VARCHAR(3) NOT NULL CHECK (currency_id = 'RUB'),
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE market_data.mcftr_history_coverage (
    covered_from DATE PRIMARY KEY,
    covered_through DATE NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (covered_from <= covered_through)
);
