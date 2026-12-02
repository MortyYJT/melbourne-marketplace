# Local infrastructure

The Compose project is `marketplace-infra`, separate from the `marketplace` deploy stack.
Scripts inherit this name from `compose.yaml`; their status and teardown operations only apply
to this dev project. Existing volumes from the old project name are not migrated or deleted.

Run from the repository root. Docker Desktop needs about 8 GiB of VM memory on Apple Silicon.
Images support native Linux arm64; no emulation or `platform: linux/amd64` is used.

```sh
cp .env.example .env
infrastructure/scripts/up.sh core
infrastructure/scripts/wait-healthy.sh
infrastructure/scripts/check-db-isolation.sh
infrastructure/scripts/check-rocketmq.sh
infrastructure/scripts/up.sh search
infrastructure/scripts/up.sh obs
infrastructure/scripts/wait-healthy.sh
infrastructure/scripts/down.sh
```

`up.sh` defaults to `core`; multiple profiles are accepted, e.g. `up.sh core search obs`.
Starting another profile preserves services already running. `wait-healthy.sh` checks every
started service (including stopped/failed containers) and defaults to a 180-second timeout,
configured with `HEALTH_TIMEOUT_SECONDS` in `.env`. Image download time is separate from startup.
Scripts need Bash, Python 3, and Docker Compose v2. Paths are resolved from the scripts, so the
working directory does not matter. For direct Compose commands, always specify the env file:

```sh
docker compose --env-file .env -f infrastructure/compose.yaml --profile core up -d
```

All published ports bind to **127.0.0.1**. These settings are for local development;
Redis, Nacos, RocketMQ, Elasticsearch, Prometheus and Jaeger have no authentication.

| Profile | Service | Host ports | Memory cap / JVM heap |
| --- | --- | --- | --- |
| core | PostgreSQL 17 | 5432 | 512 MiB |
| core | Redis 7.4 | 6379 | 256 MiB / 128 MiB data limit |
| core | Nacos 2.5.1 standalone (embedded Derby) | 8848 UI/HTTP, 9848 client gRPC, 9849 server gRPC | 768 MiB / 256–384 MiB |
| core | RocketMQ 5.3.2 NameServer | 9876 | 384 MiB / 128 MiB |
| core | RocketMQ 5.3.2 broker | 10909 fast remoting, 10911 remoting, 10912 HA | 1 GiB / 256 MiB + 128 MiB direct |
| search | Elasticsearch 8.17.4 single node | 9200 | 1280 MiB / 512 MiB |
| obs | Prometheus 3.2.1 | 19090 (`PROMETHEUS_PORT`) | 256 MiB |
| obs | Grafana 11.6.0 | 3000 | 256 MiB |
| obs | Jaeger 1.68.0 all-in-one | 16686 UI, 4317 OTLP gRPC, 4318 OTLP HTTP | 256 MiB / 10,000 traces |

Total container caps are about 4.9 GiB, leaving room for Docker and applications. These are
local smoke-test limits, not capacity recommendations. Elasticsearch's single-node cluster
may be yellow because replica shards cannot be allocated. Prometheus scrapes itself until
application services are added; Grafana provisions it as the default datasource. Jaeger uses
bounded in-memory storage, so traces disappear on restart. Persistent services use named volumes.
The RocketMQ containers briefly start as root to assign their new named-volume directories to
UID 3000, then run the JVM as the image's `rocketmq` user. The Java path is restored after
switching users because this image's `su` resets it. Nacos and Elasticsearch see two JVM
processors to keep automatically sized thread pools modest. Prometheus publishes port 19090 by default
to avoid the host's occupied 9090; change `PROMETHEUS_PORT` in `.env` when needed.

RocketMQ uses the remoting client and bundled `mqadmin` tools; **no proxy is needed** for this
client. M0-03 decides the application client: a gRPC client would require adding a proxy.
The broker advertises `127.0.0.1` for applications running on the host. When application
containers are added, set `ROCKETMQ_BROKER_IP=rocketmq-broker` and recreate the broker;
host remoting clients would then need a separately planned reachable address. Timer wheel is
enabled for timestamp-based delay messages. The smoke check creates a unique one-queue topic
and verifies send acknowledgement and the consumed body; delayed delivery is tested in M0-03.

PostgreSQL creates `user_db`, `listing_db`, `trade_db` with separate non-superuser owners.
The init script removes PUBLIC's CONNECT grants before granting each owner access. Passwords
come from `.env`, including when they contain SQL quote characters. Each service role owns
only its database; the bootstrap `postgres` administrator still manages the cluster. Logical
WAL, two replication slots, two WAL senders and `max_slot_wal_keep_size=1GB`
support local CDC and one overlapping rebuild generation. After Listing migrations,
run [search/setup-cdc.sh](search/setup-cdc.sh) as the local administrator to create
the CDC role/publication and FULL replica identity; each engine creates its own
slot. Monitor active/retained slots: the WAL cap can invalidate an abandoned slot,
which then needs a fresh generation and rebuild.

Init scripts and changed database passwords only take effect on an **empty PostgreSQL volume**.
Grafana's initial admin password likewise applies on first initialization. Edit existing users
explicitly or reset local data when changing bootstrap credentials.

`down.sh` stops all profiles and preserves volumes. To irreversibly reset local data:

```sh
infrastructure/scripts/down.sh
docker compose --env-file .env -f infrastructure/compose.yaml \
  --profile core --profile search --profile obs down --volumes
```

Configuration checks (no running stack needed):

```sh
infrastructure/tests/config-check.sh
for script in infrastructure/scripts/*.sh infrastructure/postgres/init.sh; do bash -n "$script"; done
```

See `verification/` for the recorded acceptance results and any machine-specific limitations.
