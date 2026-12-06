# Snapshot-based server-lite deployment

The server runs nginx, gateway, user, listing, trade, PostgreSQL, Redis and RocketMQ without
Maven, Git or private-repository access. User-service functionality is supplied by
M1-02; search and the remaining business services are planned. The root
multi-stage Dockerfile remains available for local/CI source builds; server-lite
uses `deploy/Dockerfile.runtime` with prebuilt Java 21 JARs.

## Build exactly the committed revision

Run shipping from a local checkout with JDK 21. `ship.sh` archives **HEAD**, builds
inside that isolated tracked snapshot with `./mvnw -B -q -DskipTests clean package`,
and assembles a checksummed bundle. Maven uses the Git commit time as
`project.build.outputTimestamp`, so retries produce reproducible JAR archives. Dirty tracked edits, untracked files, ignored
`.env` files, existing target directories and local prepared JARs do not enter it.
Commit changes before shipping them. Tests belong to the merge gate, not shipping.

The bundle contains tracked web assets, an explicit list of runtime deployment
files, four Boot JARs, `REVISION` (the full Git SHA) and `SHA256SUMS`. Its image tag
is the first 12 SHA characters. Artifact filenames currently use version
`0.1.0-SNAPSHOT`; update the copy paths when the Maven version changes.

To prepare without making any network connection:

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
deploy/ship.sh --prepare-only
# Prints a fresh deploy/prepared/<attempt-id> bundle path, ignored by Git.
```

For shipping:

```sh
DEPLOY_HOST=ubuntu@<ip> \
DEPLOY_SSH_OPTS="-i ~/.ssh/<key> -o IdentitiesOnly=yes" \
EDGE_NETWORK=deploy_default deploy/ship.sh
```

Set `EDGE_NETWORK` to the actual existing Caddy Docker network. SSH destinations
support an SSH alias, DNS name or IPv4 address, optionally prefixed by `user@`.
SSH flags are whitespace-separated, not shell code; use an SSH config alias for
key paths with spaces or more elaborate options.

`DEPLOY_DIR` defaults to the home-relative path `marketplace` (remote
`~/marketplace`). Absolute paths such as `/srv/marketplace` also work if writable.
Each component must start with an ASCII letter, digit or underscore and continue
with letters, digits, underscores, dots or hyphens. No trailing/repeated slash,
`.`/`..` component, `~`, whitespace, quotes or shell expressions are accepted.
Both remote commands start from the remote user's home, so a relative destination
has the same meaning for rsync and activation. The destination sent to rsync is
plain `host:marketplace/.staging/<attempt>/`, without shell expansion syntax.

## Release versioning

Record the release in [CHANGELOG.md](../CHANGELOG.md) before shipping. After
`ship.sh` succeeds and reports `activation=healthy`, create an annotated `vX.Y.Z`
tag on the deployed commit and push that tag:

```sh
# Use the full SHA from the shipped bundle's REVISION / activation log.
deployed_commit=FULL_DEPLOYED_SHA
git -c user.name=MortyYJT -c user.email=MortyYJT@users.noreply.github.com \
  tag -a vX.Y.Z "$deployed_commit" -m "Release vX.Y.Z"
git push origin refs/tags/vX.Y.Z
```

Use the deployed SHA even if the checkout has advanced. Tags identify healthy
deployments; `0.1.0-SNAPSHOT` JAR names and shipping/rollback behavior are unchanged.
For the initial backfill, tags `v0.1.0`, `v0.2.0` and `v0.3.0` identify `f238bfa`,
`a32fbc5` and `c6d9465` respectively. These tags are created locally; the lead
pushes them after review and merge.

## One transfer, then activation

Every invocation creates a new attempt ID, even for the same Git SHA. One
`rsync -az --delete` uploads the complete bundle into a **new, private 0700**
`.staging/<attempt>` directory. The rsync receiver creates that directory and
refuses a collision. Source bundle permissions are also 0700, so archive-mode
rsync cannot widen the staging root permissions. No transfer targets a live or
previous release. Interrupted uploads remain isolated in `.staging`; the script
exits without activation. A retry always uses a different directory.

After rsync succeeds, the client waits 30 seconds, then makes one explicit SSH
call to the staged `deploy/deploy.sh`, exporting `IMAGE_TAG` and `EDGE_NETWORK`.
There is no preflight SSH connection. Avoid opening another connection during
that interval because the server rejects connections spaced less than 30 seconds
apart. The real host needs access to Docker/Compose, the existing Caddy Docker network,
rsync, `sha256sum`, `free` and a POSIX shell. Its runtime build needs the amd64
`eclipse-temurin:21-jre` base image (cached or pullable from Docker Hub). nginx is
pinned to a multi-platform digest in Compose; activation pulls it if absent and
verifies/records its ID before touching live services. Shipping never edits DNS or the shared Caddy configuration.

## Release transaction and automatic rollback

The deployment root contains:

```text
marketplace/
  .staging/<attempt>/        # private uploads; incomplete ones are never activated
  releases/<attempt>/       # complete, checksum-verified, read-only bundles (only current and previous kept)
  current -> releases/...   # last successfully activated release
  previous -> releases/...  # release preceding current
  revisions/<full-sha> -> ../releases/... # canonical immutable payload
  revisions/<full-sha>.payload # immutable checksum/network identity, even if build fails
  attempts/<attempt>.log    # activation and rollback results
  postgres-init.sh          # first database init script, retained across releases
  .deploy-lock/             # exclusive activation lock, removed on normal exit
```

Retention (owner rule, 2026-12-06): after a healthy activation, every release other than `current` and
`previous` is removed with its `marketplace/<release-id>/*` images and its `revisions/<sha>` link (the tiny
`.payload` identity file stays). It is best effort: a failure is logged as `prune=failed` and never fails or rolls
back the activation.

Activation verifies the SHA and checksums before touching the live stack. An
exclusive directory lock prevents concurrent activations. For a new revision it
builds only runtime images in private staging, records the four JVM image IDs and pinned nginx image ID,
then promotes the complete bundle with a same-root rename and removes write
permissions. Existing releases are never overwritten. Each canonical release
uses JVM images named `marketplace/<release-id>/<service>:<git-short-sha>`, so another
revision cannot retag the images needed for rollback. `IMAGE_IDS` and
`EDGE_NETWORK` are recorded runtime metadata alongside the checksummed payload.

A full-SHA registry binds a revision to one immutable payload. The checksum and
network identity is recorded before building, so even a failed build cannot be
retried with different bytes under the same revision. A retry with the
same checksums and network reuses that release and its recorded images; it never
rebuilds or overwrites them. A different payload or network for the same revision
is rejected as a conflict before changing live state. If the canonical release
is already current, activation performs its PostgreSQL readiness/provisioning
step (when supported), then runs idempotent `compose up -d --no-build`,
checks health and recorded running application container image IDs, then returns success
without changing `current` or `previous`. Healthy, matching containers stay in
place; missing or partial containers are recreated for manual recovery. This also handles a lost success
acknowledgement: retrying B does not replace rollback A with a duplicate B.
A retry after a failed activation can activate the original complete candidate.

The script recreates the fixed **marketplace** Compose project with that release's
own web/config bind mounts and checks all backend health statuses through nginx.
Only after the health gate does it atomically replace `current` and preserve the
old release as `previous`. Previous files and images are retained automatically;
no manual backup is needed. Memory before/after and container stats are printed.
`HEALTH_ATTEMPTS` defaults to 60 with two-second pauses and can be reduced for
local failure exercises.

If `up` partially fails, the health gate fails, or a catchable signal interrupts
activation, an exit handler tears down the candidate and recreates the previous
release using its recorded image namespace, Git tag and edge network, without
building or pulling. It checks restored health and records `rollback=restored`
or `rollback=failed` in the attempt log. Pointers return to their initial values.
On a first deployment failure there is no previous release: it removes the
candidate project and leaves `current` absent, recording
`rollback=first-deploy-cleaned` (or a cleanup failure). A build failure leaves the
live deployment untouched. Any unmanaged containers (including stopped ones) or networks for the chosen
project are refused whenever `current` is absent, even for a registered retry: migrate it explicitly rather than pretending a rollback identity exists.

The edge network is external and is never removed by deployment/rollback. Other
Compose projects are untouched. SIGKILL, host failure or loss of Docker itself
cannot be recovered by a shell trap: inspect the attempt log, running containers
and lock before recovering manually. Do not delete a lock while its owner is
still deploying. Failed complete releases and incomplete staging directories
are retained for diagnosis; remove only inactive attempts after inspection.

## Manual recovery

If automatic rollback reports failure, inspect `current`, `previous` and
`attempts/`. To restore a retained known-good revision, submit its exact original
payload through the same transaction, rather than changing symlinks by hand.
Run from the deployment root in an existing server session:

```sh
root=$PWD
export MARKETPLACE_SECRETS="$root/secrets"
release="$root/releases/<known-good-release-id>"
attempt=rollback-$(date -u +%Y%m%d%H%M%S)-$$
stage="$root/.staging/$attempt"
mkdir -m 700 "$stage"
cp "$release/REVISION" "$release/SHA256SUMS" "$stage/"
cp -R "$release/deploy" "$release/web" "$stage/"
export IMAGE_TAG=$(cut -c1-12 "$release/REVISION")
export EDGE_NETWORK=$(cat "$release/EDGE_NETWORK")
sh "$stage/deploy/deploy.sh"
```

This reuses the known-good immutable images, recreates its original mounts,
checks health, then updates `current` and retains the displaced release as
`previous`. If the restoration itself fails, its exit handler attempts to restore
the release that was current before the command. A missing or retagged recorded
image is a failure; it is not silently rebuilt under the old identity.

Do not prune retained release images while they may be needed for rollback.
`current` records a successful activation; after a failed rollback it identifies
the last known-good release, not a guarantee that its containers are running.

## Ingress and runtime budget

Only nginx joins the external edge network as `marketplace-web`; JVM services
join only the project's internal backend network. No host ports are published.
Keep the existing Caddy site block:

```caddyfile
market.mortyyjt.site {
    encode gzip
    reverse_proxy marketplace-web:80
}
```

Back up, validate and gracefully reload Caddy when changing its configuration;
verify existing sites too. Set the domain's DNS A record separately.

Container limits total 2,288 MiB: four JVM services at 384 MiB each, PostgreSQL
at 128 MiB, Redis/nginx at 32 MiB each, cache Redis at 16 MiB, RocketMQ
NameServer at 160 MiB and broker at 384 MiB. JVM
heap/GC/metaspace settings are `-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m`.
Metaspace was raised from 96 MiB on 2026-12-03: the governed Listing used 90 MiB after four
hours in production and still grew slowly, and a JFR profile recording pushed local copies over
96 MiB (OutOfMemoryError: Metaspace). Container caps are unchanged.
Compose caps code cache at 48 MiB and thread stacks at 512 KiB for all four JVMs,
sets `MALLOC_ARENA_MAX=2`, and caps direct memory at 32 MiB for user / 64 MiB for
gateway. User also limits Tomcat to 50 threads and Hikari to five connections.
Redisson thread settings remain unchanged because this app does not expose them
through environment configuration. Container memory includes native allocations
as well as heap. This is a single-node deployment, not HA.
The public health endpoint uses HTTP 200 plus JSON UP/DOWN, so checking HTTP alone
is insufficient. The gate checks the body. Health is reachability, not completed
business functionality.

## Local verification (no server SSH)

```sh
python3 -m unittest discover -s deploy/tests -v
sh -n deploy/ship.sh deploy/deploy.sh
./mvnw -B verify
deploy/ship.sh --prepare-only
```

Use the printed bundle as a staged release under a disposable local root:

```sh
root=$(mktemp -d)
export MARKETPLACE_SECRETS="$root/secrets"
mkdir "$root/.staging"
# Copy the printed bundle into "$root/.staging/first-attempt".
export COMPOSE_PROJECT_NAME=marketplace-local-$$
export EDGE_NETWORK=marketplace-edge-test-$$
docker network create "$EDGE_NETWORK"
EDGE_NETWORK="$EDGE_NETWORK" \
IMAGE_TAG=$(cut -c1-12 "$root/.staging/first-attempt/REVISION") \
  sh "$root/.staging/first-attempt/deploy/deploy.sh"
# Inspect "$root/current", its health and attempts/first-attempt.log.
if [ -L "$root/current" ]; then
    release="$root/$(readlink "$root/current")"
    RELEASE_ID=$(basename "$release") IMAGE_TAG=$(cut -c1-12 "$release/REVISION") \
      docker compose -p "$COMPOSE_PROJECT_NAME" -f "$release/deploy/compose.server-lite.yaml" down
fi
docker network rm "$EDGE_NETWORK"
```

Activation prints Linux `free -h`; local macOS exercises can substitute a local
`free` reporting shim. Shipping regression tests use real temporary Git repos and
local command stubs. Protocol tests run real rsync with a local shell transport,
including interrupted transfers, and never open SSH connections. Activation tests
exercise partial `up`, unhealthy candidates, first deployment cleanup, failed
rollback recording and recovery of the already-current release. Docker integration exercises should additionally verify a
same-SHA retry and a failed candidate restoring a real previous stack.

For source-in-Docker builds instead of shipping, the unchanged root Dockerfile
remains available: `docker build --build-arg MODULE=marketplace-gateway -t
marketplace/gateway:source .` (optional `MAVEN_MIRROR_URL` build argument).

The opt-in integration driver `python3 deploy/tests/local_acceptance.py` exercises
real Docker/Compose and rsync in disposable local source/target roots. It accepts only local Unix Docker endpoints and uses a run-specific Compose
project; its safety checks remain active under `python -O`. It refuses collisions
and cleans only resources created by that run. It creates A/B fixture
commits, injects dirty/ignored files, interrupts a transfer after a completed
REVISION file, tests successful/lost-ack retries and payload conflicts, follows
the documented rollback, and forces real build/health failures and a partial
service replacement. It verifies all four image IDs, mounted paths, served bytes,
nginx configuration and outside sentinel files. Separate nginx stand-ins verify
that a shared proxy and sibling container retain their IDs, restart counts and
served bytes; they are not the production Caddy or application.

No real SSH client runs in that driver: a local shell transport replaces it.
The 30-second sleep invocation is recorded but its delay is bypassed; health
polling still uses real time. The driver retains snapshots/logs in its printed
temporary evidence directory and removes its own containers and networks.

For the current user-service data stack, prepare a committed bundle and run
`python3 deploy/tests/data_acceptance.py <printed-bundle-path>`. This local-only
check covers register/login/me through nginx, data persistence across redeploy,
registered and automatic rollback, and PostgreSQL restart after deleting a failed
release. It records `docker stats`, cgroup `memory.stat` and `memory.events` after
five login/me cycles. `--baseline` runs activation/auth/memory only for comparison
against a bundle prepared before tuning. Evidence remains under ignored
`deploy/prepared/`; only that run's containers, networks and test volumes are removed.

## User-service data (D-02)

Server-lite now provides PostgreSQL 17 (128 MiB) and Redis 7.4 (32 MiB), pinned by
image digest and included in IMAGE_IDS verification. Both use named volumes and
only the internal network; neither publishes host ports. PostgreSQL's first-init
script creates `user_db` / `user_svc`; deployment provisions `listing_db` / `listing_svc`
and `trade_db` / `trade_svc`
before activating applications on both new and existing volumes. Each login owns only
its database; PUBLIC cannot connect to either. Flyway runs as the service role.
Redis reserves 12 MiB for keys with `noeviction`; a full keyspace rejects writes
rather than evicting denylist entries. AOF uses every-second fsync (a crash can
lose the last second); automatic AOF rewrites are disabled for the small budget.
The AOF therefore grows until an operator runs `redis-cli BGREWRITEAOF` with enough memory/disk headroom.

On first activation `init-secrets.sh` generates database passwords and a matching
2048-bit RS256 PKCS#8/private + X.509/public PEM pair under `<deploy-root>/secrets`.
Files are 0600 and the directory 0700, outside all uploaded/immutable releases.
The private/public key files belong to container UID 10001, so the non-root JVM
can read their individual read-only mounts; Docker access is needed to back up
these key files. Password env files remain owned by the deploying user. Compose
loads those files locally; do not print rendered Compose configuration or inspect
environments into public logs. Never rotate/delete the files after DB creation
without an explicit database/key migration. OpenSSL and the Temurin runtime base
image are required for first-time provisioning. Later releases reuse the files.
Activation also copies the first PostgreSQL init script to `<deploy-root>/postgres-init.sh`
once. The bind mount uses that stable file, so removing an inactive failed release
cannot break PostgreSQL's next restart. Future schema changes belong in Flyway,
not in this retained first-init script. PostgreSQL readiness probes TCP on
127.0.0.1; its temporary init-only Unix socket does not mark it ready early.

M2-02/M2-03 add `LISTING_DB_PASSWORD` / `TRADE_DB_PASSWORD` to the existing
`postgres.env` without rotating existing passwords, and write the service-specific
`listing.env` / `trade.env`. A generated `internal.env` supplies the shared
`MARKETPLACE_INTERNAL_TOKEN` to Listing and Trade. Listing uses `TRADE_URL=http://trade:8083`.
Listing receives `REDIS_ADDRESS=redis://cache-redis:6379` for its five-second
public-detail cache. This separate Redis uses 8 MiB `allkeys-lru`, a 16 MiB
container cap, no persistence, and only the internal backend network. `/data`
is tmpfs, replacing the image's implicit anonymous volume. Like the existing
private Redis, it has no password or host ports. Listing has no Redis startup
dependency: failed reads go straight to PostgreSQL without attempting a cache put.
The auth Redis remains 12 MiB `noeviction` with AOF; cache pressure cannot consume
its key budget or evict logout/revocation entries. JVM caps and DB pools are unchanged.
`deploy.sh` then runs `up -d --wait postgres` before app activation. Adding the
new env-file entry recreates the PostgreSQL container while keeping its named
data volume. `provision-listing-db.sh` runs psql as the administrator inside that
container, checks that both service passwords are present, and reads them into psql
variable with `\getenv`, keeping it out of command arguments and output.
Releases with `LISTING_DB_URL` or `TRADE_DB_URL` require this checksummed helper in their shipped
bundle; a missing helper fails activation explicitly. Role/database creation is conditional, so
retries preserve existing passwords and data; REVOKE/GRANT are reapplied.
This path also covers new volumes and does not refresh or depend on the retained
first-init script. Listing and Trade then run their own Flyway migrations on startup.

**Data persists across releases and rollback.** Deployment never uses `down -v`.
Rollback stops/replaces application services only, preserving PG/Redis and their
volumes. Running-image verification in app-only rollback/recovery covers only
application services; the data services may be running newer pinned images.
It does not reverse schema changes: Flyway migrations are forward-only,
so application rollback is safe only while the previous application supports the
new schema. Back up data separately before incompatible migrations. Named-volume
names depend on the Compose project; keep the production project name stable.
With RocketMQ, the combined hard memory limit is 2,288 MiB. Measure actual shared
host usage at activation; container caps are not reserved memory. Rollback does
not downgrade infrastructure images.

Gateway routes are defined only in `marketplace-gateway/src/main/resources/application.yml`;
there is no deploy-only route list override. Server-lite sets `USER_URL=http://user:8081`
and `REDIS_ADDRESS=redis://redis:6379` on gateway; `REDIS_PASSWORD` is optional and
must match the Redis server if authentication is enabled. The current private Redis has
no password. Listing/trade receive the same private user URL for JWKS verification.
Gateway validates JWTs and checks the logout denylist; internal/JWKS paths stay private.
Start data services, then user with signing keys, then gateway. No Nacos profile is
enabled in this stack.

Registered-release recovery runs the same PostgreSQL readiness/provisioning step
for releases that include it, then reconciles the five applications with `--no-deps`.
App rollback deliberately never reconciles data containers; repair Redis separately
if needed. Releases from before M2-02 keep their original recovery behavior.
`cache-redis` is pulled, recorded in `IMAGE_IDS`, and checked on full activation
with the same pinned image as Redis. Full startup starts it; app-only rollback
and recovery leave it running and exclude it from running-image checks, as for
Redis/PostgreSQL. Start or repair it separately when needed; restarting loses
only cached snapshots and Listing continues through PostgreSQL while it is down.

All four application JVM services have 384 MiB container limits. Listing and Trade copy the user
JVM settings, including the 32 MiB direct-memory cap; their heaps remain 160 MiB.
The extra container space supports native buffers, code cache, threads and other
non-heap memory. RocketMQ adds 544 MiB of container caps; the earlier 2.0 GiB
budget estimate predates it. Monitor the actual shared host after activation.


## RocketMQ activation (D-05)

Server-lite always includes NameServer and broker, without a Compose profile gate.
Both use the `apache/rocketmq:5.3.2` multi-platform index digest
`sha256:4a80ff5cd4b0a3d3ef6dc338ce2028a85bd995648cb3aa5c3e753746d2dbc587`,
verified to contain linux/amd64 and linux/arm64 manifests. Only the internal
backend network reaches remoting; no broker/NameServer ports are published.
The [footprint measurement](rocketmq-footprint.md) records the local M3-04 probe;
NameServer/broker caps remain 160/384 MiB.

Shipping includes checksummed `rocketmq-broker.conf`. Activation pulls/records
both infrastructure images in IMAGE_IDS, starts them with `up --wait` (bounded
120-second wait), then idempotently provisions one read/write queue for each of
`trade_listing_tradability_v1`, `trade_lifecycle_v1`, `trade_expiration_v1`.
Each `mqadmin updateTopic` runs sequentially with a 32 MiB heap and exits; there
is no resident admin JVM. Only then do the applications start. Readiness/topic
failure fails activation before starting candidate apps. Full activation verifies
the running MQ image IDs; app-only rollback excludes MQ along with PG/Redis.
Registered-release recovery uses `--no-recreate` for MQ so it starts missing/stopped
services without downgrading existing infrastructure containers.

Listing and Trade set `MARKETPLACE_MQ_ENABLED=true` and
`ROCKETMQ_NAMESRV=rocketmq-namesrv:9876`. Trade publishes pending events and Listing
consumes authoritative snapshots. Expiry checks use exact deliver timestamps;
the expiry consumer/fallback scan is a separate M3-05 task.

After about 20 minutes of continuous broker outage, rows can reach the publisher's
tenth failed attempt and become FAILED. This is approximate: jitter, poll cadence
and broker timeouts affect timing. Recovery alone does not resend FAILED rows.
Investigate the logged eventId, restore broker availability, then run
`marketplace-trade/scripts/replay-outbox.sql` with an explicit event_id against
trade_db, as described in `marketplace-trade/OUTBOX.md`. Replay preserves the original
eventId/payload for inbox dedupe. The SQL is an operator tool in the source checkout,
not part of the runtime bundle. Monitor broker retry/dead-letter queues as well.

**Inbox and outbox have no retention yet.** Applied inbox IDs and SENT/FAILED outbox
rows accumulate. Monitor PostgreSQL disk growth; cleanup/retention is a follow-up,
not an automatic deletion during deployment or rollback. Broker store persists in
`rocketmq-store`; application rollback does not delete it.


## Traffic governance (M5-02)

`GOVERNANCE_ENABLED` defaults to true for Gateway, Listing and Trade in server-lite;
set it false to disable admission/hot-key/isolation rules without changing the existing
DB authority or auth denylist. Defaults and budgets are in
[ADR-012](../docs/adr/ADR-012-traffic-governance.md). No memory cap or container is added.
Gateway's separate `LIMITER_REDIS_ADDRESS=redis://cache-redis:6379` uses short-lived,
best-effort buckets on the existing evictable cache. Redis errors fail open even for
login, while the per-gateway Sentinel auth/read/write caps remain. The denylist still
uses the original private Redis, and remains fail-closed.

The edge chain is Caddy -> nginx -> Gateway. `deploy.sh` inspects the recorded
`EDGE_NETWORK` IPAM subnet and passes `EDGE_CIDR` when rendering Compose. nginx's
image entrypoint substitutes only that variable into its config template, leaving
nginx variables intact. Its real_ip module trusts that subnet and forwards one
`X-Forwarded-For $remote_addr`; Gateway uses it only with `TRUST_PROXY=true` on the
private backend. Do not broaden the trusted CIDR. When starting Compose manually,
export `EDGE_CIDR=$(docker network inspect "$EDGE_NETWORK" --format '{{(index .IPAM.Config 0).Subnet}}')`
as well. Missing/empty EDGE_CIDR fails Compose rendering. Deployment validates
that the inspected subnet is an IPv4 CIDR and fails before invoking Compose when
it is invalid; there is no fallback or IPv6 subnet-selection logic.

Gateway proxy calls have 500 ms connect / 3.5 s response timeouts, with a 10 s outer
API deadline; nginx allows 12 s. Listing authority calls have 500 ms connect / 1.5 s
read timeouts, bounded concurrency and a breaker; rejected/unavailable commands
return 503, retaining the existing idempotent recovery path. Reads remain independent.
No new HTTP retry is configured. 429 responses include problem+json and Retry-After.

Both Gateway Lettuce connections cap pending commands at 256 and reject commands
while disconnected. A request deadline alone does not remove commands retained by
a hung Redis connection. Limiter saturation/failure still fails open; the denylist
still fails closed. [The paused-Redis regression](../marketplace-gateway/src/test/java/com/melbournemarketplace/gateway/GatewayRedisQueueTests.java)
uses an established connection, not a refused port.

Gateway, Listing and Trade disable Sentinel metric file flushes with
`-Dcsp.sentinel.metric.flush.interval=0`. Record logs go to the console. Sentinel
1.8.9 still writes block logs and EagleEye self logs, so both `csp.sentinel.log.dir`
and `JM.LOG.PATH` point into `/run/sentinel`, a disposable 1 MiB tmpfs per service,
writable by UID/GID 10001. It counts against the existing 384 MiB container cap;
there is no volume or cap increase. These optional diagnostic files may be lost
when full or on restart; Micrometer counters remain the operational source.
The [review checks](../docs/experiments/m5-02-review.md) record the real startup/blocking probe.

## Listing photos (M6-02, ADR-013)

Uploaded photos live in the Docker named volume `photo-data`, which Listing writes at `/var/photos` and
nginx serves read-only at `/photos/`. The shipped bundle needs no new file: `compose.server-lite.yaml`,
`nginx.conf` and `Dockerfile.runtime` already carry the change, and `web/img/static/` ships with `web/`.

- **Expected volume name:** `marketplace_photo-data` (Compose project `marketplace`). Before the first
  activation run `docker volume ls` on the host: if that name already exists and is not ours, stop and
  rename instead of sharing it. Nothing prunes it while the stack uses it; never run `docker volume prune`
  with the stack down.
- **Ownership:** a new volume takes the owner of `/var/photos` from the first image that mounts it. The
  Listing image owns it as uid 10001, and Compose creates `listing` before `web` (web waits for gateway,
  gateway for listing). Do not start `web` alone against a missing volume.
- **Caddy:** the site block above needs no change. The only Caddy setting that could matter is a
  `request_body { max_size ... }` limit on the market site: uploads are at most about 600 KiB, so a limit
  below 1 MiB would break them (Caddy has none by default). nginx caps API bodies at 640 KiB itself.
- **Disk:** photos are capped at 300 MiB (`MARKETPLACE_PHOTOS_MAX_BYTES`), 100 per seller, with a 1.5 GiB
  free-space floor on the photo filesystem (`MARKETPLACE_PHOTOS_MIN_FREE_BYTES`). When full, uploads answer
  507 and listings can still be created with the placeholder. Watch `marketplace.photos.bytes`.
- **Rollback:** the application-only rollback keeps the volume; the previous release shows placeholders.
  The V6 migration only adds a table, so it needs no undo.
- **Manual backup** (optional, at most 300 MiB):
  `docker run --rm -v marketplace_photo-data:/v:ro -v "$PWD":/b alpine tar czf /b/photos.tgz -C /v .`
