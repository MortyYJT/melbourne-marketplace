ALTER TABLE idempotency_keys
    ADD COLUMN command_id uuid,
    ADD COLUMN command_payload jsonb,
    ADD COLUMN response_status integer,
    ADD COLUMN completed_at timestamptz;
UPDATE idempotency_keys SET response_status=201,completed_at=created_at WHERE status='COMPLETED';
-- Nullable additions keep the previous create-only application compatible during rollback.
