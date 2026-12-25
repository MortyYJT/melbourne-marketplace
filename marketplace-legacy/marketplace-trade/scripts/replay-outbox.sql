-- psql "$TRADE_DB_URL" -v event_id='<failed-event-uuid>' -f scripts/replay-outbox.sql
-- Investigate the logged failure first. Preserve the payload and eventId for inbox dedupe.
UPDATE outbox
SET status='PENDING', attempts=0, next_attempt_at=clock_timestamp(),
    lease_owner=NULL, lease_until=NULL
WHERE event_id=:'event_id'::uuid AND status='FAILED'
RETURNING event_id, event_type, status;
