CREATE TABLE search_synonyms (
    group_id uuid NOT NULL,
    language text NOT NULL,
    term text NOT NULL,
    normalized_term text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (group_id, language, term)
);
CREATE INDEX synonyms_enabled ON search_synonyms (normalized_term, language) WHERE enabled;

-- The source event may age out of the outbox before its recipients read the notification.
CREATE TABLE notifications (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users,
    event_id uuid NOT NULL,
    subject_id uuid NOT NULL,
    business_key text NOT NULL,
    type text NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    read_at timestamptz CHECK (read_at >= created_at),
    UNIQUE (user_id, business_key)
);
CREATE INDEX notifications_newest ON notifications (user_id, created_at DESC, id DESC);
CREATE INDEX notifications_unread ON notifications (user_id, created_at DESC, id DESC) WHERE read_at IS NULL;

CREATE TABLE email_deliveries (
    id uuid PRIMARY KEY,
    notification_id uuid NOT NULL UNIQUE REFERENCES notifications,
    batch_key text,
    status text NOT NULL CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'UNKNOWN', 'FAILED', 'SKIPPED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    next_attempt_at timestamptz,
    lease_owner uuid,
    lease_until timestamptz,
    provider_id text,
    last_error text,
    sent_at timestamptz,
    CHECK ((lease_owner IS NOT NULL) = (status = 'SENDING')),
    CHECK ((lease_until IS NOT NULL) = (status = 'SENDING')),
    CHECK ((sent_at IS NOT NULL) = (status = 'SENT'))
);
CREATE INDEX email_batch ON email_deliveries (batch_key);
CREATE INDEX email_pending ON email_deliveries (next_attempt_at, id) WHERE status = 'PENDING';
CREATE INDEX email_lease ON email_deliveries (lease_until, id) WHERE status = 'SENDING';

CREATE TABLE idempotency_keys (
    user_id uuid NOT NULL REFERENCES users,
    operation text NOT NULL,
    request_key text NOT NULL,
    request_hash text NOT NULL,
    status text NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    claim_token uuid,
    resource_id uuid,
    response_code integer CHECK (response_code BETWEEN 100 AND 599),
    response_body jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_until timestamptz,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    PRIMARY KEY (user_id, operation, request_key),
    CHECK ((claim_token IS NOT NULL) = (status = 'IN_PROGRESS')),
    CHECK ((lease_until IS NOT NULL) = (status = 'IN_PROGRESS')),
    CHECK ((response_code IS NOT NULL) = (status = 'COMPLETED')),
    CHECK (response_body IS NULL OR status = 'COMPLETED')
);
CREATE INDEX idempotency_expiry ON idempotency_keys (status, expires_at);

CREATE TABLE outbox (
    event_id uuid PRIMARY KEY,
    aggregate_id uuid NOT NULL,
    aggregate_type text NOT NULL CHECK (aggregate_type IN ('LISTING', 'OFFER', 'TRADE', 'RISK')),
    aggregate_version bigint NOT NULL CHECK (aggregate_version > 0),
    event_type text NOT NULL,
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version > 0),
    payload jsonb NOT NULL,
    correlation_id text NOT NULL,
    status text NOT NULL CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    deliver_at timestamptz,
    next_attempt_at timestamptz,
    lease_owner uuid,
    lease_until timestamptz,
    last_error text,
    sent_at timestamptz,
    CHECK ((lease_owner IS NOT NULL) = (status = 'SENDING')),
    CHECK ((lease_until IS NOT NULL) = (status = 'SENDING')),
    CHECK ((sent_at IS NOT NULL) = (status = 'SENT'))
);
CREATE INDEX outbox_pending ON outbox (next_attempt_at, event_id) WHERE status = 'PENDING';
CREATE INDEX outbox_lease ON outbox (lease_until, event_id) WHERE status = 'SENDING';

CREATE TABLE inbox (
    consumer text NOT NULL,
    event_id uuid NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (consumer, event_id)
);
CREATE INDEX inbox_processed ON inbox (processed_at);

CREATE TABLE reminder_jobs (
    id uuid PRIMARY KEY,
    subject_type text NOT NULL CHECK (subject_type IN ('LISTING', 'TRADE')),
    subject_id uuid NOT NULL,
    node text NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    status text NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'TRIGGERED', 'SKIPPED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    due_at timestamptz NOT NULL,
    valid_until timestamptz CHECK (valid_until > due_at),
    next_attempt_at timestamptz,
    lease_owner uuid,
    lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (subject_type, subject_id, node, generation),
    CHECK ((lease_owner IS NOT NULL) = (status = 'PROCESSING')),
    CHECK ((lease_until IS NOT NULL) = (status = 'PROCESSING'))
);
CREATE INDEX reminder_due ON reminder_jobs (due_at, id) WHERE status = 'PENDING';
CREATE INDEX reminder_retry ON reminder_jobs (next_attempt_at, id) WHERE status = 'PENDING';
CREATE INDEX reminder_lease ON reminder_jobs (lease_until, id) WHERE status = 'PROCESSING';
