-- Run as the local PostgreSQL administrator in listing_db after Listing migrations.
-- SELECT + control UPDATE are SQL-level limits, not replication isolation:
-- REPLICATION can create a logical slot and decode every listing_db row change,
-- and can drop/occupy any cluster slot (the local cap is two).
ALTER TABLE listings REPLICA IDENTITY FULL;
CREATE TABLE IF NOT EXISTS search_cdc_heartbeat (
    id integer PRIMARY KEY CHECK (id=1),
    marker text NOT NULL,
    touched_at timestamptz NOT NULL
);
INSERT INTO search_cdc_heartbeat VALUES (1,'setup',clock_timestamp()) ON CONFLICT DO NOTHING;
\getenv password CDC_PASSWORD
SELECT format('CREATE ROLE listing_search_cdc LOGIN REPLICATION PASSWORD %L', :'password')
WHERE NOT EXISTS(SELECT FROM pg_roles WHERE rolname='listing_search_cdc') \gexec
GRANT CONNECT ON DATABASE listing_db TO listing_search_cdc;
GRANT USAGE ON SCHEMA public TO listing_search_cdc;
GRANT SELECT ON listings,search_cdc_heartbeat TO listing_search_cdc;
GRANT UPDATE ON search_cdc_heartbeat TO listing_search_cdc;
SELECT 'CREATE PUBLICATION marketplace_search FOR TABLE public.listings,public.search_cdc_heartbeat'
WHERE NOT EXISTS(SELECT FROM pg_publication WHERE pubname='marketplace_search') \gexec
ALTER PUBLICATION marketplace_search SET TABLE public.listings,public.search_cdc_heartbeat;
