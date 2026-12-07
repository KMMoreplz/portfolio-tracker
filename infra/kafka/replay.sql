-- Run only against the owning service DB, in an operator session, after investigating
-- why this exact event exhausted retries. For broker-sync replace public.portfolio_outbox
-- with broker_sync.outbox. This preserves the published identity and bytes.
BEGIN;
UPDATE public.portfolio_outbox
   SET dead_at = NULL, attempts = 0, next_attempt_at = statement_timestamp()
 WHERE event_id = :'event_id'::uuid AND dead_at IS NOT NULL AND published_at IS NULL
RETURNING event_id, topic, partition_key, aggregate_sequence;
-- Inspect one returned row, then commit explicitly, or roll back.
