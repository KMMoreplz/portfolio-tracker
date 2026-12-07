GRANT SELECT, INSERT ON market_data.tracking_event_inbox TO market_runtime;
GRANT SELECT, INSERT ON market_data.tracking_event_watermark TO market_runtime;
GRANT UPDATE (required_sequence) ON market_data.tracking_event_watermark TO market_runtime;
