CREATE TABLE user_contacts (
    user_id uuid NOT NULL REFERENCES users,
    channel text NOT NULL CHECK (channel IN ('WECHAT', 'PHONE', 'WHATSAPP', 'EMAIL')),
    contact_value text NOT NULL CHECK (contact_value ~ '[^[:space:]]'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (user_id, channel)
);

CREATE TABLE refresh_families (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_at timestamptz CHECK (revoked_at >= created_at)
);
CREATE INDEX refresh_families_user ON refresh_families (user_id);

CREATE TABLE refresh_tokens (
    token_hash text PRIMARY KEY,
    family_id uuid NOT NULL REFERENCES refresh_families,
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL CHECK (expires_at > issued_at),
    consumed_at timestamptz CHECK (consumed_at >= issued_at AND consumed_at < expires_at)
);
CREATE INDEX refresh_tokens_family ON refresh_tokens (family_id);
CREATE INDEX refresh_tokens_expiry ON refresh_tokens (expires_at);
CREATE UNIQUE INDEX uq_unconsumed_refresh ON refresh_tokens (family_id) WHERE consumed_at IS NULL;

CREATE TABLE risk_flag_periods (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at timestamptz CHECK (ended_at >= started_at),
    trigger_count integer NOT NULL CHECK (trigger_count > 0),
    threshold integer NOT NULL CHECK (threshold > 0)
);
CREATE UNIQUE INDEX uq_current_risk_period ON risk_flag_periods (user_id) WHERE ended_at IS NULL;
CREATE INDEX risk_period_history ON risk_flag_periods (user_id, started_at DESC);

CREATE TABLE categories (
    id uuid PRIMARY KEY,
    parent_id uuid REFERENCES categories CHECK (parent_id <> id),
    code text NOT NULL UNIQUE,
    name_zh text NOT NULL,
    name_en text NOT NULL,
    enabled boolean NOT NULL DEFAULT true
);
CREATE INDEX categories_parent ON categories (parent_id);

-- Lock the prospective parent so adding a child cannot race with moving that parent.
CREATE FUNCTION check_category_depth() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    grandparent uuid;
BEGIN
    SELECT parent_id INTO grandparent FROM categories WHERE id = NEW.parent_id FOR UPDATE;
    IF grandparent IS NOT NULL OR EXISTS (SELECT FROM categories WHERE parent_id = NEW.id) THEN
        RAISE EXCEPTION 'Only two category levels are allowed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER categories_two_levels AFTER INSERT OR UPDATE OF parent_id ON categories
    FOR EACH ROW WHEN (NEW.parent_id IS NOT NULL) EXECUTE FUNCTION check_category_depth();

CREATE TABLE suburb_distances (
    origin_id uuid NOT NULL REFERENCES suburbs,
    target_id uuid NOT NULL REFERENCES suburbs,
    distance_m integer NOT NULL CHECK (distance_m >= 0),
    dataset_version text NOT NULL,
    PRIMARY KEY (origin_id, target_id),
    CHECK (origin_id <> target_id OR distance_m = 0)
);
CREATE INDEX suburb_distances_radius ON suburb_distances (origin_id, distance_m, target_id);

CREATE TABLE listings (
    id uuid PRIMARY KEY,
    seller_id uuid NOT NULL REFERENCES users,
    active_trade_id uuid,
    status text NOT NULL CHECK (status IN ('DRAFT', 'AVAILABLE', 'RESERVED', 'SOLD', 'OFFLINE')),
    offline_reason text CHECK (offline_reason ~ '[^[:space:]]'),
    sale_source text CHECK (sale_source ~ '[^[:space:]]'),
    content_version bigint NOT NULL DEFAULT 1 CHECK (content_version > 0),
    read_version bigint NOT NULL DEFAULT 1 CHECK (read_version > 0),
    expiry_generation bigint NOT NULL DEFAULT 1 CHECK (expiry_generation > 0),
    remaining_us bigint CHECK (remaining_us > 0),
    published_at timestamptz,
    expires_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (id, seller_id),
    CHECK ((status = 'RESERVED') = (active_trade_id IS NOT NULL)),
    CHECK ((status = 'RESERVED') = (remaining_us IS NOT NULL)),
    CHECK ((status = 'AVAILABLE') = (expires_at IS NOT NULL)),
    CHECK (status NOT IN ('AVAILABLE', 'RESERVED') OR published_at IS NOT NULL),
    CHECK (expires_at > published_at),
    CHECK ((status = 'OFFLINE') = (offline_reason IS NOT NULL)),
    CHECK ((status = 'SOLD') = (sale_source IS NOT NULL))
);
CREATE INDEX listings_seller ON listings (seller_id, created_at DESC, id DESC);
CREATE INDEX listings_newest ON listings (published_at DESC, id DESC) WHERE status = 'AVAILABLE';
CREATE INDEX listings_expiry ON listings (expires_at, id) WHERE status = 'AVAILABLE';

CREATE TABLE listing_versions (
    listing_id uuid NOT NULL REFERENCES listings,
    version_no bigint NOT NULL CHECK (version_no > 0),
    category_id uuid REFERENCES categories,
    suburb_id uuid REFERENCES suburbs,
    price_cents bigint CHECK (price_cents BETWEEN 0 AND 9007199254740991),
    original_price_cents bigint CHECK (original_price_cents BETWEEN 0 AND 9007199254740991),
    title text,
    description text,
    price_mode text CHECK (price_mode IN ('FIXED', 'NEGOTIABLE', 'FREE')),
    appearance text CHECK (appearance IN ('NEW', 'LIKE_NEW', 'LIGHT_WEAR', 'VISIBLE_WEAR', 'HEAVY_WEAR')),
    function_status text CHECK (function_status IN ('WORKING', 'PARTIAL', 'NOT_WORKING', 'UNTESTED', 'NOT_APPLICABLE')),
    function_note text,
    brand text,
    model text,
    delivery_modes text[] NOT NULL DEFAULT '{}',
    search_vector tsvector NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (listing_id, version_no),
    CHECK ((price_mode = 'FREE') = (price_cents = 0)),
    CHECK (delivery_modes <@ ARRAY['PICKUP', 'PUBLIC_MEETUP', 'SELLER_DELIVERY']),
    CHECK (cardinality(delivery_modes) = ('PICKUP' = ANY(delivery_modes))::int
        + ('PUBLIC_MEETUP' = ANY(delivery_modes))::int + ('SELLER_DELIVERY' = ANY(delivery_modes))::int)
);
CREATE INDEX listing_versions_search ON listing_versions USING gin (search_vector);
ALTER TABLE listings ADD CONSTRAINT fk_listing_content FOREIGN KEY (id, content_version)
    REFERENCES listing_versions (listing_id, version_no) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE photos (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES users,
    request_key text NOT NULL,
    request_hash text NOT NULL,
    object_key text NOT NULL UNIQUE,
    thumb_key text NOT NULL UNIQUE,
    image_status text NOT NULL CHECK (image_status IN ('UPLOADING', 'READY', 'DELETING', 'DELETED')),
    thumb_status text NOT NULL CHECK (thumb_status IN ('UPLOADING', 'READY', 'DELETING', 'DELETED')),
    bytes bigint NOT NULL CHECK (bytes > 0),
    width integer NOT NULL CHECK (width > 0),
    height integer NOT NULL CHECK (height > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ready_at timestamptz,
    image_cleanup_at timestamptz,
    thumb_cleanup_at timestamptz,
    UNIQUE (owner_id, request_key)
);
CREATE INDEX photos_image_cleanup ON photos (image_status, image_cleanup_at);
CREATE INDEX photos_thumb_cleanup ON photos (thumb_status, thumb_cleanup_at);
CREATE INDEX photos_incomplete ON photos (created_at) WHERE ready_at IS NULL;

CREATE TABLE listing_version_images (
    listing_id uuid NOT NULL,
    version_no bigint NOT NULL,
    photo_id uuid NOT NULL REFERENCES photos,
    position smallint NOT NULL CHECK (position BETWEEN 1 AND 9),
    superseded_at timestamptz,
    PRIMARY KEY (listing_id, version_no, position),
    UNIQUE (listing_id, version_no, photo_id),
    FOREIGN KEY (listing_id, version_no) REFERENCES listing_versions
);
CREATE INDEX listing_version_images_photo ON listing_version_images (photo_id);

CREATE TABLE favorites (
    user_id uuid NOT NULL REFERENCES users,
    listing_id uuid NOT NULL REFERENCES listings,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (user_id, listing_id)
);
CREATE INDEX favorites_newest ON favorites (user_id, created_at DESC, listing_id DESC);
