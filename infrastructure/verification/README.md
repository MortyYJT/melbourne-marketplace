# M0-02 review verification — 2026-12-01

The current dev Compose project is **`marketplace-infra`**, separate from deployment's
`marketplace` project. The scripts obtain the project name from `compose.yaml` through
`common.sh`; none hardcode the old name. Old project volumes were left untouched.

## Changes and actual checks

- Renamed the Compose project to prevent cross-stack status, teardown and deployment guards.
- Broker healthcheck now uses Bash TCP `/dev/tcp/127.0.0.1/10911`, matching NameServer's
  approach. It no longer starts an mqadmin JVM every five seconds.
- Elasticsearch container limit is 1280 MiB; its 512 MiB heap and image version are unchanged.

| Command | Actual result |
| --- | --- |
| `infrastructure/tests/config-check.sh` | Exit 0: marketplace-infra; 9 profiled services, TCP broker probe, 1280 MiB ES limit, loopback ports and logical WAL |
| `infrastructure/scripts/up.sh core` then `infrastructure/scripts/wait-healthy.sh` | Exit 0; postgres, redis, nacos, rocketmq-namesrv and rocketmq-broker all healthy in 12.4 seconds with cached images (`core-start.txt`) |
| `infrastructure/scripts/check-rocketmq.sh` | Exit 0; `SEND_OK`, `Consume ok`, exact body received (`rocketmq-smoke.txt`) |
| `infrastructure/scripts/check-db-isolation.sh` | Exit 0; all 3 own-DB connections accepted and all 6 cross-DB connections rejected (`db-isolation.txt`) |
| `docker inspect marketplace-infra-rocketmq-broker-1 --format '{{json .Config.Healthcheck.Test}}'` | `["CMD-SHELL","bash -c \"echo > /dev/tcp/127.0.0.1/10911\""]` |
| `infrastructure/scripts/down.sh` | Exit 0; all renamed project containers and its network removed, named volumes retained (`shutdown.txt`) |
| `for script in infrastructure/scripts/*.sh infrastructure/postgres/init.sh; do bash -n "$script"; done` | Exit 0 |
| `git diff --check` | Exit 0 |

The project-name assertion was changed first and failed against the old configuration;
the same test now passes. The added checks assert the broker's TCP probe and Elasticsearch's
1280 MiB limit against normalized Compose output.

Post-teardown checks:

```sh
docker ps -a --filter label=com.docker.compose.project=marketplace-infra --format '{{.Names}}'
docker volume ls --filter label=com.docker.compose.project=marketplace-infra --format '{{.Name}}'
```

The first returned no containers. The second retained all seven named core volumes.
Sorted container ID/name lists outside `marketplace-infra` and old `marketplace` volume lists
matched snapshots taken before teardown. No unrelated containers or old dev volumes were removed.

## Learning notes

Entry points: `up.sh` / `wait-healthy.sh` / `down.sh` load `common.sh`, which invokes the
infrastructure Compose file. The project's name scopes all these Compose operations.
The lightweight TCP probe checks the broker listener; the explicit smoke script separately
verifies the stronger message send/consume behavior.

1. Why give dev and deployment different project names? Compose groups services and resources
   by project, so sharing one makes status and lifecycle commands cross stack boundaries.
2. What does a TCP healthcheck prove? The listener accepts connections; a send/consume smoke
   test proves the actual messaging path, with higher cost that belongs outside frequent probes.
3. Why can Elasticsearch need more RAM than its JVM heap? Native buffers, threads and mapped
   files also consume container memory; increasing the cap leaves headroom without growing heap.

No versions changed. No contract questions remain. Search/observability runtime results from
before this narrowly scoped review fix are preserved under [pre-project-rename](pre-project-rename/README.md),
with their original container names and measurements. They are historical evidence, not a claim
that those profiles were rerun under the new project name; this review reran core as requested.
