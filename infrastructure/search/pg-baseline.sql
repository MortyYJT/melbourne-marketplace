CREATE INDEX IF NOT EXISTS listings_search_english ON listings
USING gin(to_tsvector('english',title || ' ' || description));
CREATE TABLE IF NOT EXISTS baseline_suburb_centroids(suburb text PRIMARY KEY,lat double precision NOT NULL,lon double precision NOT NULL);
\getenv password BASELINE_PASSWORD
SELECT format('CREATE ROLE listing_search_baseline LOGIN PASSWORD %L', :'password')
WHERE NOT EXISTS(SELECT FROM pg_roles WHERE rolname='listing_search_baseline') \gexec
GRANT CONNECT ON DATABASE listing_db TO listing_search_baseline;
GRANT USAGE ON SCHEMA public TO listing_search_baseline;
GRANT SELECT ON listings,baseline_suburb_centroids TO listing_search_baseline;
ALTER ROLE listing_search_baseline SET default_transaction_read_only=on;
