#!/bin/sh
set -eu
# Read the secret inside PostgreSQL's container, after Compose reloads postgres.env.
: "${LISTING_DB_PASSWORD:?LISTING_DB_PASSWORD is missing from the PostgreSQL container}"
: "${TRADE_DB_PASSWORD:?TRADE_DB_PASSWORD is missing from the PostgreSQL container}"
psql --username "$POSTGRES_USER" --dbname postgres --set=ON_ERROR_STOP=1 <<'SQL'
\getenv pw LISTING_DB_PASSWORD
SELECT format('CREATE ROLE listing_svc LOGIN PASSWORD %L', :'pw')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='listing_svc') \gexec
SELECT 'CREATE DATABASE listing_db OWNER listing_svc'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname='listing_db') \gexec
REVOKE ALL ON DATABASE listing_db FROM PUBLIC;
GRANT CONNECT ON DATABASE listing_db TO listing_svc;
\getenv trade_pw TRADE_DB_PASSWORD
SELECT format('CREATE ROLE trade_svc LOGIN PASSWORD %L', :'trade_pw')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='trade_svc') \gexec
SELECT 'CREATE DATABASE trade_db OWNER trade_svc'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname='trade_db') \gexec
REVOKE ALL ON DATABASE trade_db FROM PUBLIC;
GRANT CONNECT ON DATABASE trade_db TO trade_svc;
SQL
