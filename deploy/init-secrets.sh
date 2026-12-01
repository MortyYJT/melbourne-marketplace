#!/bin/sh
set -eu
umask 077
secrets=$1
mkdir -p "$secrets"
chmod 700 "$secrets"
if [ ! -f "$secrets/postgres.env" ]; then
    printf 'POSTGRES_PASSWORD=%s\nUSER_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" "$(openssl rand -hex 24)" > "$secrets/postgres.env"
fi
if [ ! -f "$secrets/user.env" ]; then
    grep '^USER_DB_PASSWORD=' "$secrets/postgres.env" > "$secrets/user.env"
fi
if ! grep -q '^LISTING_DB_PASSWORD=' "$secrets/postgres.env"; then
    printf 'LISTING_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" >> "$secrets/postgres.env"
fi
if [ ! -f "$secrets/listing.env" ]; then
    grep '^LISTING_DB_PASSWORD=' "$secrets/postgres.env" > "$secrets/listing.env"
fi
if ! grep -q '^TRADE_DB_PASSWORD=' "$secrets/postgres.env"; then
    printf 'TRADE_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" >> "$secrets/postgres.env"
fi
if [ ! -f "$secrets/trade.env" ]; then
    grep '^TRADE_DB_PASSWORD=' "$secrets/postgres.env" > "$secrets/trade.env"
fi
if [ ! -f "$secrets/internal.env" ]; then
    printf 'MARKETPLACE_INTERNAL_TOKEN=%s\n' "$(openssl rand -hex 24)" > "$secrets/internal.env"
fi
if [ ! -f "$secrets/user-private.pem" ]; then
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$secrets/user-private.pem" 2>/dev/null
fi
if [ ! -f "$secrets/user-public.pem" ]; then
    openssl pkey -in "$secrets/user-private.pem" -pubout -out "$secrets/user-public.pem"
fi
# The JVM stays non-root. Its bind-mounted 0600 key files must belong to its UID.
docker run --rm --user 0 --entrypoint chown -v "$secrets:/secrets" eclipse-temurin:21-jre \
    10001:10001 /secrets/user-private.pem /secrets/user-public.pem
