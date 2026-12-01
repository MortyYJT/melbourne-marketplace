#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
docker compose --env-file "$root/.env.example" -f "$root/infrastructure/compose.yaml" --profile core --profile search --profile obs config --format json | python3 -c '
import json, sys
c = json.load(sys.stdin)
assert c["name"] == "marketplace-infra"
assert len(c["services"]) == 9
assert c["services"]["rocketmq-broker"]["healthcheck"]["test"] == ["CMD-SHELL", "bash -c \"echo > /dev/tcp/127.0.0.1/10911\""]
assert int(c["services"]["elasticsearch"]["mem_limit"]) == 1280 * 1024 * 1024
for name, service in c["services"].items():
    assert service.get("healthcheck"), name
    assert service.get("profiles"), name
    for port in service.get("ports", []):
        assert port["host_ip"] == "127.0.0.1", (name, port)
assert "wal_level=logical" in " ".join(c["services"]["postgres"]["command"])
print("PASS: marketplace-infra; 9 profiled services, TCP broker probe, 1280 MiB ES limit, loopback ports and logical WAL")
'
