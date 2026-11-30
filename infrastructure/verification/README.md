# M0-02 verification — 2026-11-30

Implementation commit: `68c2685` (configuration and scripts).

## Successful checks

- `infrastructure/tests/config-check.sh` exited 0:
  `PASS: 9 profiled services, healthchecks, loopback ports and logical WAL`.
- `bash -n infrastructure/scripts/*.sh infrastructure/postgres/init.sh` exited 0.
- `git diff --check` exited 0.
- Docker client/server: 29.6.1, native `darwin/arm64` / `linux/arm64`;
  Docker VM memory: 8,321,515,520 bytes.
- `docker buildx imagetools inspect <image> --raw` confirmed Linux arm64 and
  amd64 entries for all eight distinct images; see `architectures.txt`.
  Some metadata requests needed retries because of network errors.
- `infrastructure/scripts/down.sh` exited 0; output was empty (`shutdown.txt`).
- `docker ps --filter label=com.docker.compose.project=marketplace --format '{{.Names}}'`
  exited 0 with no containers.
- `docker stats --no-stream` exited 0 with empty output (`memory.txt`), because
  no containers are running. This is **not** a measured memory acceptance result.

## Blocked live checks

All three required starts were attempted with the scripts, exited 1 before containers
were created, and have their actual Docker errors preserved in `core-start.txt`,
`search-start.txt`, and `obs-start.txt`. Docker Hub and Elastic registry authentication
or manifest requests fail with `EOF`. Repeated direct pulls gave the same failure.
A temporary local-cache workaround using the Daocloud registry mirror downloaded
some layers but hit `EOF` / TLS handshake timeouts on others and did not complete.
Those pulls were stopped. No machine-wide proxy/registry settings were changed, and
Compose still references the official repositories.

- `infrastructure/scripts/wait-healthy.sh`: failed after its 180-second deadline;
  see `wait-healthy.txt`. No services could start because images were unavailable.
- `infrastructure/scripts/check-db-isolation.sh` exited 1:
  `service "postgres" is not running` (`db-isolation.txt`).
- `infrastructure/scripts/check-rocketmq.sh` exited 1:
  `service "rocketmq-broker" is not running` (`rocketmq-smoke.txt`).

**Live acceptance is incomplete.** There is no claimed core startup under three minutes,
DB isolation success, RocketMQ delivery success, healthy search/obs startup or measured
container memory usage. Repeat the README commands after registry connectivity is restored.
First startup details (image tools, health endpoints, resource caps) remain unverified
against the actual images on this machine. No volumes were removed.

## Test-first evidence

Before implementation, `infrastructure/tests/config-check.sh` exited 1 because
`.env.example` and `infrastructure/compose.yaml` did not exist. After implementation,
the same configuration assertions passed. This checks configuration only; it does not
substitute for the real PostgreSQL and RocketMQ acceptance checks above.
