-- Keep the multiplier exact when PostgreSQL scales a one-microsecond interval.
ALTER TABLE cancellation_events ADD COLUMN window_us bigint NOT NULL DEFAULT 2592000000000
    CONSTRAINT cancellation_window_range CHECK (window_us BETWEEN 1 AND 9007199254740992);

-- The UTC expression is immutable and orders exits independently of cancellation order.
CREATE INDEX cancellation_actor_expiry ON cancellation_events (
    actor_id, ((occurred_at AT TIME ZONE 'UTC') + window_us * interval '1 microsecond') DESC
);
