#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
exec docker compose -p "${DEV_PROJECT:-marketplace-dev}" -f scripts/target/compose.json "$@"
