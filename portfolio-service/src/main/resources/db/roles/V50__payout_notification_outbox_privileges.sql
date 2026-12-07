GRANT INSERT ON payout_notification_candidate TO portfolio_runtime;
GRANT SELECT (owner_id,effect_id,kind,route) ON payout_notification_candidate TO portfolio_runtime;
GRANT USAGE ON SEQUENCE payout_notification_sequence TO portfolio_runtime;
