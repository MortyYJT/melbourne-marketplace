ALTER TABLE listings ADD COLUMN read_version bigint NOT NULL DEFAULT 1
    CHECK (read_version BETWEEN 1 AND 9007199254740991);

CREATE FUNCTION increment_listing_read_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.read_version := OLD.read_version + 1;
    RETURN NEW;
END
$$;

CREATE TRIGGER listing_read_version BEFORE UPDATE ON listings
    FOR EACH ROW EXECUTE FUNCTION increment_listing_read_version();
