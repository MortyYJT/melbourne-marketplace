#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
: "${CDC_ADMIN_URL:?Point psql at local listing_db as its administrator}"
: "${CDC_PASSWORD:?Set the local CDC reader password}"
export CDC_PASSWORD
psql "$CDC_ADMIN_URL" -v ON_ERROR_STOP=1 -f infrastructure/search/cdc-setup.sql
psql "$CDC_ADMIN_URL" -v ON_ERROR_STOP=1 -c 'SHOW wal_level' -c 'SHOW max_replication_slots' -c 'SHOW max_wal_senders' -c 'SHOW max_slot_wal_keep_size'
