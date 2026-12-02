ALTER TABLE outbox ADD COLUMN trace_context jsonb NOT NULL DEFAULT '{}'::jsonb;
CREATE INDEX outbox_failed ON outbox(event_id) WHERE status='FAILED';
