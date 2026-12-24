CREATE TABLE suburbs (
    id uuid PRIMARY KEY,
    code text NOT NULL UNIQUE,
    name text NOT NULL,
    postcode text NOT NULL,
    dataset_version text NOT NULL,
    latitude double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180)
);
CREATE INDEX suburbs_name_postcode ON suburbs (name, postcode);

CREATE TABLE users (
    id uuid PRIMARY KEY,
    email text NOT NULL CHECK (email <> '' AND email = btrim(email)),
    password_hash text NOT NULL,
    display_name text NOT NULL CHECK (btrim(display_name) <> ''),
    default_suburb_id uuid REFERENCES suburbs (id),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX users_email_case_insensitive ON users (lower(email));
