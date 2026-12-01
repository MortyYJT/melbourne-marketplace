#!/bin/sh
set -eu
psql --username "$POSTGRES_USER" --dbname postgres --set=ON_ERROR_STOP=1 \
    --set=user_password="$USER_DB_PASSWORD" --set=listing_password="$LISTING_DB_PASSWORD" <<'SQL'
CREATE ROLE user_svc LOGIN PASSWORD :'user_password';
CREATE DATABASE user_db OWNER user_svc;
REVOKE ALL ON DATABASE user_db FROM PUBLIC;
GRANT CONNECT ON DATABASE user_db TO user_svc;
CREATE ROLE listing_svc LOGIN PASSWORD :'listing_password';
CREATE DATABASE listing_db OWNER listing_svc;
REVOKE ALL ON DATABASE listing_db FROM PUBLIC;
GRANT CONNECT ON DATABASE listing_db TO listing_svc;
SQL
