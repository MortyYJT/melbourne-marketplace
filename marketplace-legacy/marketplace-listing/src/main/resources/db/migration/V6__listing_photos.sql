-- Registry of uploaded photos (ADR-013). The bytes live on a volume; this table exists for the
-- storage caps, upload idempotency and garbage collection. Listings keep referencing photos
-- through listings.image_refs, so nothing else changes. A new table keeps the previous release
-- compatible during rollback.
CREATE TABLE listing_photos (
    id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    request_key uuid NOT NULL,
    request_hash char(64) NOT NULL,
    bytes integer NOT NULL CHECK (bytes > 0),
    width integer NOT NULL CHECK (width BETWEEN 1 AND 2048),
    height integer NOT NULL CHECK (height BETWEEN 1 AND 2048),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- Same scope as ADR-006: one key per user. The row doubles as the idempotency record.
    UNIQUE (seller_id, request_key)
);
