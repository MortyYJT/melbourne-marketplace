#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/common.sh"
# TCP forces password authentication rather than the image's local trust socket.
for owner in user listing trade; do
  for database in user listing trade; do
    if output="$(compose exec -T postgres sh -c '
      case "$1" in
        user) export PGPASSWORD="$USER_DB_PASSWORD";;
        listing) export PGPASSWORD="$LISTING_DB_PASSWORD";;
        trade) export PGPASSWORD="$TRADE_DB_PASSWORD";;
      esac
      exec psql -h 127.0.0.1 -U "${1}_svc" -d "${2}_db" -v ON_ERROR_STOP=1 -Atc "SELECT current_user, current_database()"
    ' sh "$owner" "$database" 2>&1)"; then
      [[ "$owner" == "$database" ]] || { echo "FAIL: ${owner}_svc accessed ${database}_db"; exit 1; }
      echo "PASS: $output"
    else
      [[ "$owner" != "$database" && "$output" == *'permission denied for database'* ]] || { echo "$output" >&2; exit 1; }
      echo "PASS: ${owner}_svc rejected from ${database}_db (permission denied)"
    fi
  done
done
