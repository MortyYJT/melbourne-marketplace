#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/common.sh"
timeout="$(compose config --environment | sed -n 's/^HEALTH_TIMEOUT_SECONDS=//p')"
deadline=$((SECONDS + ${timeout:-180}))
while (( SECONDS < deadline )); do
  status="$(compose --profile core --profile search --profile obs ps --all --format json)"
  if printf '%s' "$status" | python3 -c '
import json, sys
text = sys.stdin.read().strip()
rows = json.loads(text) if text.startswith("[") else [json.loads(line) for line in text.splitlines() if line]
if not rows:
    sys.exit(1)
sys.exit(0 if all(r["State"] == "running" and r.get("Health") == "healthy" for r in rows) else 1)
'; then
    compose --profile core --profile search --profile obs ps
    echo 'PASS: all started services healthy'
    exit 0
  fi
  sleep 3
done
compose --profile core --profile search --profile obs ps --all
compose --profile core --profile search --profile obs logs --tail 30 >&2
echo "FAIL: services did not become healthy within ${timeout:-180}s" >&2
exit 1
