CREATE TABLE offers (
    id uuid PRIMARY KEY,
    listing_id uuid NOT NULL,
    buyer_id uuid NOT NULL REFERENCES users,
    seller_id uuid NOT NULL REFERENCES users,
    listing_version_no bigint NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    current_round integer NOT NULL DEFAULT 1 CHECK (current_round > 0),
    status text NOT NULL CHECK (status IN ('PENDING_SELLER', 'PENDING_BUYER', 'ACCEPTED',
        'REJECTED', 'WITHDRAWN', 'EXPIRED', 'CLOSED')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (buyer_id <> seller_id),
    CHECK (expires_at > created_at),
    FOREIGN KEY (listing_id, listing_version_no) REFERENCES listing_versions,
    FOREIGN KEY (listing_id, seller_id) REFERENCES listings (id, seller_id),
    UNIQUE (id, listing_id, listing_version_no, buyer_id, seller_id)
);
CREATE UNIQUE INDEX uq_waiting_offer ON offers (listing_id, buyer_id)
    WHERE status IN ('PENDING_SELLER', 'PENDING_BUYER');
CREATE INDEX offers_expiry ON offers (expires_at, id) WHERE status IN ('PENDING_SELLER', 'PENDING_BUYER');
CREATE INDEX offers_buyer ON offers (buyer_id, created_at DESC, id DESC);
CREATE INDEX offers_seller ON offers (seller_id, created_at DESC, id DESC);

CREATE TABLE offer_rounds (
    offer_id uuid NOT NULL REFERENCES offers,
    actor_id uuid NOT NULL REFERENCES users,
    round_no integer NOT NULL CHECK (round_no > 0),
    action text NOT NULL CHECK (action IN ('SUBMIT', 'COUNTER', 'UPDATE', 'AGREE')),
    message text CHECK (char_length(message) <= 200),
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL CHECK (expires_at > occurred_at),
    PRIMARY KEY (offer_id, round_no),
    CHECK ((round_no = 1) = (action = 'SUBMIT'))
);
ALTER TABLE offers ADD CONSTRAINT fk_offer_current_round FOREIGN KEY (id, current_round)
    REFERENCES offer_rounds (offer_id, round_no) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE trades (
    id uuid PRIMARY KEY,
    listing_id uuid NOT NULL,
    offer_id uuid NOT NULL UNIQUE,
    buyer_id uuid NOT NULL REFERENCES users,
    seller_id uuid NOT NULL REFERENCES users,
    end_actor_id uuid REFERENCES users,
    listing_version_no bigint NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 0 AND 9007199254740991),
    accepted_round integer NOT NULL,
    status text NOT NULL CHECK (status IN ('PENDING_CONFIRMATION', 'RESERVED', 'PENDING_COMPLETION',
        'COMPLETED', 'CANCELLED', 'EXPIRED', 'CLOSED')),
    end_reason text CHECK (end_reason ~ '[^[:space:]]'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    reservation_due_at timestamptz NOT NULL,
    reserved_at timestamptz,
    buyer_confirmed_at timestamptz,
    seller_confirmed_at timestamptz,
    completion_due_at timestamptz,
    completed_at timestamptz,
    ended_at timestamptz,
    UNIQUE (listing_id, id),
    FOREIGN KEY (offer_id, listing_id, listing_version_no, buyer_id, seller_id)
        REFERENCES offers (id, listing_id, listing_version_no, buyer_id, seller_id),
    FOREIGN KEY (offer_id, accepted_round) REFERENCES offer_rounds (offer_id, round_no),

    CHECK (reservation_due_at > created_at),
    CHECK (reserved_at >= created_at AND reserved_at < reservation_due_at),
    -- A cancellation is possible either before or after reservation confirmation.
    CHECK (status = 'CANCELLED' OR
        (reserved_at IS NOT NULL) = (status IN ('RESERVED', 'PENDING_COMPLETION', 'COMPLETED', 'CLOSED'))),
    CHECK (num_nonnulls(buyer_confirmed_at, seller_confirmed_at) = CASE
        WHEN status = 'COMPLETED' THEN 2
        WHEN status IN ('PENDING_COMPLETION', 'CLOSED') THEN 1
        ELSE 0 END),
    CHECK ((completion_due_at IS NOT NULL) = (status IN ('PENDING_COMPLETION', 'COMPLETED', 'CLOSED'))),
    CHECK (buyer_confirmed_at >= reserved_at AND buyer_confirmed_at < completion_due_at),
    CHECK (seller_confirmed_at >= reserved_at AND seller_confirmed_at < completion_due_at),
    CHECK ((completed_at IS NOT NULL) = (status = 'COMPLETED')),
    CHECK (completed_at = greatest(buyer_confirmed_at, seller_confirmed_at) AND completed_at = ended_at),
    CHECK ((ended_at IS NOT NULL) = (status IN ('COMPLETED', 'CANCELLED', 'EXPIRED', 'CLOSED'))),
    CHECK ((end_reason IS NOT NULL) = (status IN ('CANCELLED', 'EXPIRED', 'CLOSED'))),
    CHECK (ended_at >= coalesce(reserved_at, created_at)),
    CHECK (status <> 'EXPIRED' OR ended_at >= reservation_due_at),
    CHECK (status <> 'CLOSED' OR ended_at >= completion_due_at),
    CHECK (end_actor_id IN (buyer_id, seller_id)),
    CHECK (end_actor_id IS NULL OR status IN ('CANCELLED', 'COMPLETED'))
);
CREATE UNIQUE INDEX uq_active_trade_per_listing ON trades (listing_id)
    WHERE status IN ('PENDING_CONFIRMATION', 'RESERVED', 'PENDING_COMPLETION');
CREATE UNIQUE INDEX uq_completed_trade_per_listing ON trades (listing_id) WHERE status = 'COMPLETED';
CREATE INDEX trades_reservation_due ON trades (reservation_due_at, id) WHERE status = 'PENDING_CONFIRMATION';
CREATE INDEX trades_completion_due ON trades (completion_due_at, id) WHERE status = 'PENDING_COMPLETION';
CREATE INDEX trades_buyer ON trades (buyer_id, created_at DESC, id DESC);
CREATE INDEX trades_seller ON trades (seller_id, created_at DESC, id DESC);

ALTER TABLE listings ADD CONSTRAINT fk_listing_active_trade FOREIGN KEY (id, active_trade_id)
    REFERENCES trades (listing_id, id) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE trade_status_history (
    trade_id uuid NOT NULL REFERENCES trades,
    trade_version bigint NOT NULL CHECK (trade_version > 0),
    actor_id uuid REFERENCES users,
    from_status text CHECK (from_status IN ('PENDING_CONFIRMATION', 'RESERVED', 'PENDING_COMPLETION')),
    to_status text NOT NULL CHECK (to_status IN ('PENDING_CONFIRMATION', 'RESERVED', 'PENDING_COMPLETION',
        'COMPLETED', 'CANCELLED', 'EXPIRED', 'CLOSED')),
    action text NOT NULL CHECK (action ~ '[^[:space:]]'),
    actor_type text NOT NULL CHECK (actor_type IN ('BUYER', 'SELLER', 'SYSTEM')),
    trigger_source text NOT NULL,
    reason text CHECK (reason ~ '[^[:space:]]'),
    correlation_id text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (trade_id, trade_version),
    CHECK ((trade_version = 1) = (from_status IS NULL)),
    CHECK ((actor_type = 'SYSTEM') = (actor_id IS NULL)),
    CHECK (CASE
        WHEN from_status IS NULL THEN to_status = 'PENDING_CONFIRMATION'
        WHEN from_status = 'PENDING_CONFIRMATION' THEN to_status IN ('RESERVED', 'CANCELLED', 'EXPIRED')
        WHEN from_status = 'RESERVED' THEN to_status IN ('PENDING_COMPLETION', 'CANCELLED')
        WHEN from_status = 'PENDING_COMPLETION' THEN to_status IN ('COMPLETED', 'CLOSED')
    END)
);

-- Grants survive removal of a current contact value. The channel is the permission.
CREATE TABLE trade_contact_grants (
    trade_id uuid NOT NULL REFERENCES trades,
    owner_id uuid NOT NULL REFERENCES users,
    channel text NOT NULL CHECK (channel IN ('WECHAT', 'PHONE', 'WHATSAPP', 'EMAIL')),
    granted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (trade_id, owner_id, channel)
);
CREATE INDEX grants_owner ON trade_contact_grants (owner_id, channel, trade_id);

CREATE TABLE cancellation_events (
    trade_id uuid PRIMARY KEY REFERENCES trades,
    actor_id uuid NOT NULL REFERENCES users,
    actor_role text NOT NULL CHECK (actor_role IN ('BUYER', 'SELLER')),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX cancellation_actor_time ON cancellation_events (actor_id, occurred_at DESC);
