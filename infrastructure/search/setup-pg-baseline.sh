#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
: "${BASELINE_ADMIN_URL:?Point psql at local listing_db as an admin able to create roles/indexes}"
: "${BASELINE_PASSWORD:?Set the local baseline reader password}"
export BASELINE_PASSWORD
# No service migration changes; this index/reference table is local experiment setup.
psql "$BASELINE_ADMIN_URL" -v ON_ERROR_STOP=1 -f infrastructure/search/pg-baseline.sql
# Dataset names are pinned source-controlled identifiers, not user input.
python3 - <<'PY' | psql "$BASELINE_ADMIN_URL" -v ON_ERROR_STOP=1
import csv
with open('marketplace-search/src/main/resources/search/suburb-centroids-v1.csv') as source:
 for row in csv.DictReader(source):
  name=row['suburb'].replace("'","''")
  print(f"INSERT INTO baseline_suburb_centroids VALUES ('{name}',{row['lat']},{row['lon']}) ON CONFLICT (suburb) DO UPDATE SET lat=excluded.lat,lon=excluded.lon;")
PY
