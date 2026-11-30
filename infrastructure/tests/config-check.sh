#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
docker compose --env-file "$root/.env.example" -f "$root/infrastructure/compose.yaml" --profile core --profile search --profile obs config --format json | python3 -c '
import json, sys
c = json.load(sys.stdin)
assert c["name"] == "marketplace"
assert len(c["services"]) == 9
for name, service in c["services"].items():
    assert service.get("healthcheck"), name
    assert service.get("profiles"), name
    for port in service.get("ports", []):
        assert port["host_ip"] == "127.0.0.1", (name, port)
assert "wal_level=logical" in " ".join(c["services"]["postgres"]["command"])
print("PASS: 9 profiled services, healthchecks, loopback ports and logical WAL")
'
