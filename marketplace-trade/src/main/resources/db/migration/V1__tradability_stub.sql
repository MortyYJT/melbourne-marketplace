-- Temporary authority boundary for M2-03. M3 adds offers/trades and the transactional outbox.
CREATE TABLE tradable_listings (
    listing_id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    status text NOT NULL CHECK (status IN ('ELIGIBLE','INELIGIBLE','RESERVED','SOLD')),
    active_trade_id uuid,
    version bigint NOT NULL CHECK (version BETWEEN 1 AND 9007199254740991),
    updated_at timestamptz NOT NULL,
    CHECK ((status = 'RESERVED') = (active_trade_id IS NOT NULL))
);
CREATE TABLE tradability_commands (
    command_id uuid PRIMARY KEY,
    request_hash char(64) NOT NULL,
    response_status integer,
    response_body jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
