CREATE TABLE listings (
    id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    title text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 120),
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 5000),
    category varchar(40) NOT NULL CHECK (category ~ '^[a-z][a-z0-9-]*$'),
    condition text NOT NULL CHECK (condition IN ('NEW', 'LIKE_NEW', 'GOOD', 'FAIR', 'POOR')),
    price_cents bigint NOT NULL CHECK (price_cents BETWEEN 0 AND 9007199254740991),
    image_refs text[] NOT NULL CHECK (cardinality(image_refs) BETWEEN 1 AND 10),
    suburb text NOT NULL CHECK (char_length(suburb) BETWEEN 1 AND 100),
    status text NOT NULL CHECK (status IN ('DRAFT', 'AVAILABLE', 'RESERVED', 'SOLD', 'OFFLINE')),
    content_version bigint NOT NULL CHECK (content_version BETWEEN 1 AND 9007199254740991),
    tradability_version bigint NOT NULL CHECK (tradability_version BETWEEN 0 AND 9007199254740991),
    archived boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK ((status = 'DRAFT') = (tradability_version = 0))
);
CREATE INDEX listings_public_newest ON listings (created_at DESC, id DESC)
    WHERE NOT archived AND status IN ('AVAILABLE', 'RESERVED', 'SOLD');
CREATE INDEX listings_owner_newest ON listings (seller_id, created_at DESC, id DESC);

CREATE TABLE idempotency_keys (
    user_id uuid NOT NULL,
    route text NOT NULL,
    request_key uuid NOT NULL,
    -- No FK: create claims its future listing ID before the listing transaction starts.
    listing_id uuid NOT NULL,
    request_hash char(64) NOT NULL,
    status text NOT NULL CHECK (status IN ('IN_PROGRESS', 'UNCERTAIN', 'COMPLETED')),
    claim_token uuid NOT NULL,
    lease_until timestamptz NOT NULL,
    response_body jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (user_id, route, request_key),
    CHECK ((status = 'COMPLETED') = (response_body IS NOT NULL))
);
CREATE INDEX listing_unfinished ON idempotency_keys (listing_id)
    WHERE status IN ('IN_PROGRESS', 'UNCERTAIN');
