> Historical results before the Compose project was renamed to `marketplace-infra`.
> Container names, label filters and commands below are preserved as actually run against
> the old `marketplace` project; use the parent verification README for current commands.

# M0-02 runtime verification — 2026-12-01

Rebased onto main `2b0f727`. No image versions changed. This run supersedes the earlier
registry-blocked results. Docker Desktop 29.6.1 runs Linux arm64 with 8,321,515,520 bytes of VM RAM.

## Runtime fixes discovered before passing

- RocketMQ broker initially exited 255 with `ScheduleMessageService.configFilePath` NPE.
  Its new log/store volumes were root-owned (0755) while the image runs UID 3000; preparing
  ownership before dropping to `rocketmq` fixed startup. The user switch also reset PATH,
  so startup restores the image's `/opt/java/openjdk/bin` path. The JVM runs as `rocketmq`,
  and its final JVM options override the image's large default heaps.
- Prometheus initially failed to bind `127.0.0.1:9090`: address already in use.
  `PROMETHEUS_PORT` defaults to 19090. Container port/datasource URL remain 9090.
- The first combined memory sample placed Nacos at 747.8 MiB / 768 MiB. Limiting JVM-visible
  processors to two for Nacos and Elasticsearch reduced automatically sized thread pools;
  the final Nacos sample is 556.7 MiB. Original sample: `memory-before-cpu-limit.txt`.
- Registry downloads still required one core retry after an EOF. Successful startup timing
  below excludes image downloads. No global registry/proxy settings were changed.

## Commands and actual results

Commands below ran from the repository root. Evidence files preserve real output with
trailing whitespace removed.

| Command | Result | Evidence |
| --- | --- | --- |
| `git rebase main` | Success onto `2b0f727`, no conflicts | Git history |
| `infrastructure/scripts/up.sh core` then `infrastructure/scripts/wait-healthy.sh` | Exit 0; all five core services healthy in 15.5 seconds with images cached, from stopped containers | `core-start.txt` |
| `infrastructure/scripts/check-db-isolation.sh` | Exit 0; 3 own-DB connections accepted and all 6 cross-DB connections rejected | `db-isolation.txt` |
| `infrastructure/scripts/check-rocketmq.sh` | Exit 0; `SEND_OK`, `Consume ok`, exact smoke body received | `rocketmq-smoke.txt` |
| `infrastructure/scripts/up.sh obs` then `infrastructure/scripts/wait-healthy.sh` | Exit 0; Prometheus, Grafana and Jaeger healthy in 6.7 seconds; core remained healthy | `obs-start.txt` |
| `infrastructure/scripts/up.sh search` then `infrastructure/scripts/wait-healthy.sh` | Exit 0; Elasticsearch healthy in 6.6 seconds; existing core services remained healthy | `search-start.txt` |
| `infrastructure/tests/config-check.sh` | Exit 0; 9 services, profiles, healthchecks, loopback ports, logical WAL | Console |
| `for script in infrastructure/scripts/*.sh infrastructure/postgres/init.sh; do bash -n "$script"; done` | Exit 0; all scripts parse | Console |

Additional commands run against the actual PostgreSQL and broker containers:

```sh
docker compose --env-file .env -f infrastructure/compose.yaml exec -T postgres \
  psql -U postgres -d postgres \
  -c 'SELECT datname, pg_get_userbyid(datdba) AS owner FROM pg_database WHERE datname IN ($$user_db$$,$$listing_db$$,$$trade_db$$);' \
  -c 'SHOW wal_level;' -c 'SHOW max_replication_slots;' -c 'SHOW max_wal_senders;' \
  -c 'SELECT version();'
docker compose --env-file .env -f infrastructure/compose.yaml exec -T postgres \
  psql -U postgres -Atc 'SELECT rolname, rolsuper, rolcreatedb, rolcreaterole FROM pg_roles WHERE rolname LIKE $$%_svc$$'
docker compose --env-file .env -f infrastructure/compose.yaml exec -T rocketmq-broker \
  sh mqadmin getBrokerConfig -b 127.0.0.1:10911
```

Results: PostgreSQL 17.12 on aarch64; the three database owners match their service roles;
`wal_level=logical`, `max_replication_slots=10`, `max_wal_senders=10`. All three roles
have `rolsuper=f`, `rolcreatedb=f`, `rolcreaterole=f`. Broker settings include
`timerWheelEnable=true`, `brokerIP1=127.0.0.1`, `mappedFileSizeCommitLog=67108864`.
See `postgres.txt` and `rocketmq-config.txt`.

```sh
curl -fsS http://127.0.0.1:19090/-/ready
curl -fsS http://127.0.0.1:3000/api/health
docker logs marketplace-grafana-1 2>&1 | rg 'inserting datasource'
curl -fsS -X POST http://127.0.0.1:4318/v1/traces \
  -H 'Content-Type: application/json' -d '{"resourceSpans":[]}'
```

All exited 0: Prometheus reports ready, Grafana reports database `ok` and version 11.6.0,
Grafana logged provisioned Prometheus datasource UID `prometheus`, and Jaeger accepted OTLP
HTTP with `{"partialSuccess":{}}`.

## Learning notes

Entry points: `up.sh` loads `common.sh`, selects Compose profiles, and starts services.
PostgreSQL's image runs the init script only on an empty data volume; the isolation script
uses TCP/password authentication to prove DB grants. The RocketMQ smoke script creates a
unique topic, sends through bundled remoting tools and checks the returned body.

Principle: database grants enforce service isolation; health and acceptance checks prove
actual behavior rather than configuration intent. Local trade-offs: standalone stores,
async broker flush, limited heaps, disabled local auth/security, and in-memory traces.

1. Why revoke PUBLIC CONNECT? Roles inherit PUBLIC grants; removing only another role's
   explicit grant does not remove inherited access.
2. Why logical WAL? Debezium needs logical row changes; slots retain WAL and need monitoring.
3. NameServer versus broker? NameServer supplies routes; the broker stores and delivers
   messages, including timer-wheel scheduling. Remoting needs no proxy; a future gRPC client does.

## Final combined result and teardown

`final-health.txt`: all nine services report `running / healthy`: postgres, redis, nacos,
rocketmq-namesrv, rocketmq-broker, elasticsearch, prometheus, grafana and jaeger.
`curl -fsS http://127.0.0.1:9200/_cluster/health` exited 0 and reports single-node green.
`docker image inspect <all eight images> --format '{{index .RepoTags 0}} {{.Os}}/{{.Architecture}} {{index .RepoDigests 0}}'`
confirmed every downloaded image is `linux/arm64`; exact digests are in `local-images.txt`.

`docker stats --no-stream` exited 0; full actual output is in `memory.txt`. Usage in MiB:
Elasticsearch 911.4, Nacos 556.7, broker 618.5, NameServer 160.8, Grafana 80.68,
Prometheus 22.92, PostgreSQL 21.7, Jaeger 12.06, Redis 10.73. Combined: about 2.34 GiB.
This is a local smoke-test sample, not a workload capacity measurement.

`infrastructure/scripts/down.sh` exited 0. `docker ps -a --filter label=com.docker.compose.project=marketplace --format '{{.Names}}'`
exited 0 with empty output. `docker volume ls --filter label=com.docker.compose.project=marketplace --format '{{.Name}}'`
listed all ten named volumes retained. See `shutdown.txt`. `git diff --check` exited 0.

No acceptance blockers or contract changes remain. Future application containers must adjust
the broker's advertised loopback address, and a future gRPC client needs a proxy. Timestamp-based
message delivery remains part of the M0-03 compatibility spike; this task verified the enabled
broker setting and an actual normal send/consume path. Local disabled authentication, async
flush, limited resource caps and in-memory Jaeger are deliberate development trade-offs.
