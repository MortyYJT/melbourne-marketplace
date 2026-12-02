#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
exec docker compose -p marketplace-dev -f scripts/target/compose.json "$@"
