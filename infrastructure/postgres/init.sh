#!/usr/bin/env bash
set -euo pipefail
# psql variables quote passwords as SQL literals, including embedded quotes.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  --set=user_password="$USER_DB_PASSWORD" \
  --set=listing_password="$LISTING_DB_PASSWORD" \
  --set=trade_password="$TRADE_DB_PASSWORD" <<'SQL'
CREATE ROLE user_svc LOGIN PASSWORD :'user_password';
CREATE ROLE listing_svc LOGIN PASSWORD :'listing_password';
CREATE ROLE trade_svc LOGIN PASSWORD :'trade_password';
CREATE DATABASE user_db OWNER user_svc;
CREATE DATABASE listing_db OWNER listing_svc;
CREATE DATABASE trade_db OWNER trade_svc;
-- CONNECT is inherited from PUBLIC by default: remove it before granting the owner.
REVOKE CONNECT ON DATABASE user_db, listing_db, trade_db, postgres, template1 FROM PUBLIC;
GRANT CONNECT ON DATABASE user_db TO user_svc;
GRANT CONNECT ON DATABASE listing_db TO listing_svc;
GRANT CONNECT ON DATABASE trade_db TO trade_svc;
SQL
