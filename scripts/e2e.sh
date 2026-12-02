#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
exec python3 scripts/e2e.py "${1:-http://localhost:8088}"
