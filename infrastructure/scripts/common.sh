#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ ! -f "$root/.env" ]]; then
  echo 'Copy .env.example to .env before starting the stack.' >&2
  exit 1
fi
compose() {
  docker compose --env-file "$root/.env" -f "$root/infrastructure/compose.yaml" "$@"
}
