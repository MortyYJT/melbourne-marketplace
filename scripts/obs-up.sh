#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Existing infra tooling owns .env validation; do not invent or print credentials.
source infrastructure/scripts/common.sh
docker compose -p marketplace-observability --env-file "$root/.env" -f infrastructure/compose.yaml \
    -f infrastructure/compose.obs-local.yaml --profile obs up -d prometheus grafana jaeger
