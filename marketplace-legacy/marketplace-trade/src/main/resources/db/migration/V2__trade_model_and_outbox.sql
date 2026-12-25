-- Keep V1 authority/command rows intact, including legacy RESERVED rows without a trade.
CREATE TABLE offers (
    id uuid PRIMARY KEY,
    listing_id uuid NOT NULL REFERENCES tradable_listings(listing_id),
    buyer_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    currency text NOT NULL DEFAULT 'AUD' CHECK (currency = 'AUD'),
    status text NOT NULL CHECK (status IN ('OPEN','ACCEPTED','REJECTED','WITHDRAWN','EXPIRED')),
    version bigint NOT NULL CHECK (version BETWEEN 1 AND 9007199254740991),
    trade_id uuid,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (buyer_id <> seller_id),
    CHECK ((status = 'ACCEPTED') = (trade_id IS NOT NULL))
);
CREATE UNIQUE INDEX one_open_offer_per_buyer_listing ON offers(buyer_id,listing_id) WHERE status='OPEN';
CREATE INDEX offers_buyer_newest ON offers(buyer_id,created_at DESC,id DESC);
CREATE INDEX offers_seller_newest ON offers(seller_id,created_at DESC,id DESC);
CREATE INDEX offers_listing_open ON offers(listing_id) WHERE status='OPEN';

CREATE TABLE trades (
    id uuid PRIMARY KEY,
    listing_id uuid NOT NULL REFERENCES tradable_listings(listing_id),
    offer_id uuid NOT NULL UNIQUE REFERENCES offers(id),
    buyer_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    currency text NOT NULL DEFAULT 'AUD' CHECK (currency = 'AUD'),
    status text NOT NULL CHECK (status IN ('RESERVED','PAID_SIMULATED','COMPLETED','CANCELLED')),
    version bigint NOT NULL CHECK (version BETWEEN 1 AND 9007199254740991),
    payment_due_at timestamptz NOT NULL,
    buyer_confirmed_at timestamptz,
    seller_confirmed_at timestamptz,
    cancellation_reason text CHECK (cancellation_reason IN ('BUYER_CANCELLED','SELLER_CANCELLED','PAYMENT_TIMEOUT')),
    cancelled_at timestamptz,
    completed_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (buyer_id <> seller_id),
    CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)),
    CHECK ((status = 'CANCELLED') = (cancellation_reason IS NOT NULL)),
    CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
    CHECK ((status = 'COMPLETED') = (buyer_confirmed_at IS NOT NULL AND seller_confirmed_at IS NOT NULL)),
    CHECK (status <> 'RESERVED' OR (buyer_confirmed_at IS NULL AND seller_confirmed_at IS NULL)),
    CHECK (cancellation_reason IS DISTINCT FROM 'PAYMENT_TIMEOUT' OR (buyer_confirmed_at IS NULL AND seller_confirmed_at IS NULL))
);
ALTER TABLE offers ADD CONSTRAINT offers_trade_fk FOREIGN KEY (trade_id) REFERENCES trades(id);
CREATE UNIQUE INDEX one_active_trade_per_listing ON trades(listing_id) WHERE status IN ('RESERVED','PAID_SIMULATED');
CREATE INDEX trades_payment_due ON trades(payment_due_at,id) WHERE status='RESERVED';
CREATE INDEX trades_buyer_newest ON trades(buyer_id,created_at DESC,id DESC);
CREATE INDEX trades_seller_newest ON trades(seller_id,created_at DESC,id DESC);

-- These immutable records are the simulated payment/refund audit trail (no real funds).
CREATE TABLE simulated_payments (
    id uuid PRIMARY KEY,
    trade_id uuid NOT NULL UNIQUE REFERENCES trades(id),
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    currency text NOT NULL CHECK (currency = 'AUD'),
    simulated_at timestamptz NOT NULL,
    UNIQUE (id,trade_id)
);
CREATE TABLE simulated_refunds (
    id uuid PRIMARY KEY,
    trade_id uuid NOT NULL UNIQUE REFERENCES trades(id),
    payment_id uuid NOT NULL,
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    currency text NOT NULL CHECK (currency = 'AUD'),
    simulated_at timestamptz NOT NULL,
    FOREIGN KEY (payment_id,trade_id) REFERENCES simulated_payments(id,trade_id)
);

-- Public command claims are separate from V1's atomic internal command receipts.
CREATE TABLE idempotency_keys (
    user_id uuid NOT NULL,
    route text NOT NULL,
    request_key uuid NOT NULL,
    request_hash char(64) NOT NULL,
    status text NOT NULL CHECK (status IN ('IN_PROGRESS','COMPLETED')),
    claim_token uuid NOT NULL,
    lease_until timestamptz NOT NULL,
    response_status integer,
    response_body jsonb,
    response_location text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (user_id,route,request_key),
    CHECK ((status = 'COMPLETED') = (response_status IS NOT NULL AND response_body IS NOT NULL AND completed_at IS NOT NULL))
);
CREATE TABLE outbox (
    event_id uuid PRIMARY KEY,
    aggregate_type text NOT NULL,
    aggregate_id uuid NOT NULL,
    aggregate_version bigint NOT NULL CHECK (aggregate_version BETWEEN 1 AND 9007199254740991),
    event_type text NOT NULL,
    schema_version integer NOT NULL CHECK (schema_version >= 1),
    payload jsonb NOT NULL,
    occurred_at timestamptz NOT NULL,
    correlation_id text NOT NULL,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENDING','SENT','FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_owner text,
    lease_until timestamptz
);
CREATE INDEX outbox_pending ON outbox(next_attempt_at,event_id) WHERE status IN ('PENDING','SENDING');
