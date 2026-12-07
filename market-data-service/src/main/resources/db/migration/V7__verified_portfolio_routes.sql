-- Old ticker-only routes remain quarantined until the catalog owner confirms the listing.
ALTER TABLE portfolio_tracking_mapping
    ADD COLUMN source_name TEXT,
    ADD COLUMN external_id TEXT,
    ADD COLUMN issue_isin TEXT,
    ADD COLUMN trading_class TEXT,
    ADD COLUMN instrument_kind TEXT,
    ADD COLUMN currency TEXT,
    ADD CONSTRAINT mapping_listing_shape CHECK (
        num_nonnulls(source_name, external_id, issue_isin, trading_class, instrument_kind, currency)=0 OR
        (num_nonnulls(source_name, external_id, issue_isin, trading_class, instrument_kind, currency)=6
         AND btrim(source_name)<>'' AND external_id ~ '^[A-Za-z0-9._-]{1,80}$'
         AND issue_isin ~ '^[A-Z]{2}[A-Z0-9]{9}[0-9]$' AND trading_class ~ '^[A-Za-z0-9._-]{1,32}$'
         AND instrument_kind IN ('share','bond','etf') AND currency ~ '^[A-Z]{3}$'));
-- V3 has a single UNIQUE constraint: ticker alone was its routing identity.
DO $$ DECLARE old_name name; BEGIN
    SELECT conname INTO STRICT old_name FROM pg_constraint WHERE conrelid='portfolio_tracking_mapping'::regclass AND contype='u';
    EXECUTE format('ALTER TABLE portfolio_tracking_mapping DROP CONSTRAINT %I',old_name);
END $$;
