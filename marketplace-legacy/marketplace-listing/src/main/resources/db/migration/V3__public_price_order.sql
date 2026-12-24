-- The 30k-row baseline scanned/sorted all AVAILABLE rows to return the first 20 prices.
CREATE INDEX listings_public_price ON listings (status, price_cents, created_at DESC, id DESC)
    WHERE NOT archived;
