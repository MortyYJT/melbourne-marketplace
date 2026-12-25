CREATE TABLE users (
    id uuid PRIMARY KEY,
    email text NOT NULL,
    password_hash varchar(60) NOT NULL,
    display_name text NOT NULL CHECK (btrim(display_name) <> ''),
    default_suburb text CHECK (default_suburb IS NULL OR btrim(default_suburb) <> ''),
    created_at timestamptz NOT NULL
);
CREATE UNIQUE INDEX users_email_case_insensitive ON users (lower(email));

CREATE TABLE refresh_families (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id),
    revoked_at timestamptz
);
CREATE INDEX refresh_families_user ON refresh_families (user_id);

CREATE TABLE refresh_tokens (
    token_hash char(64) PRIMARY KEY,
    family_id uuid NOT NULL REFERENCES refresh_families(id),
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz
);
CREATE INDEX refresh_tokens_family ON refresh_tokens (family_id);
