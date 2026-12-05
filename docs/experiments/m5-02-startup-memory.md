# M5-02 startup memory

These samples are the pre-review snapshot committed in `cd79580`; later queue/log
controls are verified in the [review checks](m5-02-review.md). These startup samples
are not measurements of retained heap under a paused Redis.

Sentinel 1.8.9 is retained. The measured startup increase is below 1 MiB each
for used heap and metaspace in all three services. This is the combined change
from the library and governance beans, not an isolated library allocation profile.
No server container or memory cap changed. M5-03 owns load/fault comparisons.

## Method and environment

Local Apple M5 (10 logical CPUs, 24 GiB), Temurin 21.0.13.1+2 arm64, Docker
Desktop engine 29.6.1 (7.75 GiB VM). PostgreSQL 17.12 and Redis 7.4.12 run in
local containers, with random loopback ports. No shared-server access.

The baseline is 775c6d6's packaged Gateway/Listing/Trade JARs, copied before
implementation; governed JARs enable the rules. Gateway adds sentinel-core;
Listing/Trade add sentinel-core and sentinel-parameter-flow-control, all BOM-managed
1.8.9. No starter, dashboard, transport module or Resilience4j.

Each phase starts each app three times, sequentially, with MQ off, governance on,
`-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m -XX:MaxDirectMemorySize=32m
-XX:ActiveProcessorCount=2`. The processor option is a JVM hint, not a CPU quota.
Production Gateway retains its existing 64 MiB direct-memory cap; this comparison
uses the same 32 MiB setting for every sample in both phases. Apps run as local
JVMs, not 384 MiB containers; their deployed container caps remain 384 MiB.

After actuator health becomes UP, wait three seconds, force GC with `jcmd GC.run`,
then capture `jcmd GC.heap_info`. Heap is the sum of used new/tenured generation;
metaspace is used, not committed. Baseline first starts migrate the empty DBs;
repeats reuse them. Startup timings therefore include initialization variance,
and are not evidence of a performance improvement. No business traffic warms the
Sentinel request slots. This measures startup retention, **not** peak/native RSS,
steady-load memory or a guarantee against OOM. No Maven/experiment runs concurrently
with the samples. Raw CSV, all 18 heap-info captures and environment details are in
[results/m5-02-memory](results/m5-02-memory/).

## Results

All figures are KiB, median of three; parentheses give min–max.

| App | Baseline heap | Governed heap | Delta | Baseline metaspace | Governed metaspace | Delta |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Gateway | 28,955 (28,942–28,959) | 29,121 (29,118–29,123) | +166 | 59,963 (59,936–59,986) | 60,526 (60,515–60,540) | +563 |
| Listing | 35,821 (35,818–36,016) | 36,109 (36,101–36,151) | +288 | 76,976 (76,954–77,314) | 77,528 (77,511–77,531) | +552 |
| Trade | 28,404 (28,368–28,493) | 28,490 (28,378–28,505) | +86 | 63,963 (63,962–64,276) | 64,230 (64,204–64,240) | +267 |

| App | Baseline startup ms, median (range) | Governed startup ms, median (range) |
| --- | ---: | ---: |
| Gateway | 1,961 (1,924–2,146) | 1,922 (1,893–1,928) |
| Listing | 2,762 (2,760–3,402) | 2,948 (2,868–3,050) |
| Trade | 2,111 (2,000–2,308) | 2,117 (2,095–2,220) |

## Reproduce

Use JDK 21 and Docker locally. Keep other verifies/experiments idle during samples.
From the repo root, build the baseline in a disposable detached worktree (not the
shared server), then build the task branch:

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
mkdir -p target/m5-memory/baseline
git worktree add --detach target/m5-baseline 775c6d6
(cd target/m5-baseline && ./mvnw -B -pl marketplace-gateway,marketplace-listing,marketplace-trade -am -DskipTests package)
cp target/m5-baseline/marketplace-gateway/target/marketplace-gateway-*.jar target/m5-memory/baseline/
cp target/m5-baseline/marketplace-listing/target/marketplace-listing-*.jar target/m5-memory/baseline/
cp target/m5-baseline/marketplace-trade/target/marketplace-trade-*.jar target/m5-memory/baseline/
git worktree remove target/m5-baseline

docker run --rm -d --name m5-memory-pg -e POSTGRES_PASSWORD=memory-test -p 127.0.0.1::5432 postgres:17
docker run --rm -d --name m5-memory-redis -p 127.0.0.1::6379 redis:7.4
docker exec m5-memory-pg pg_isready -U postgres
# Wait for PostgreSQL readiness before starting samples.
python3 scripts/m5-startup-memory.py baseline
./mvnw -B -pl marketplace-gateway,marketplace-listing,marketplace-trade -am -DskipTests package
python3 scripts/m5-startup-memory.py governed
docker stop m5-memory-pg m5-memory-redis
```

The script writes CSV, JVM logs and heap-info snapshots to `target/m5-memory`;
only dummy local credentials are used.

## Entry points and trade-offs

[ADR-012](../adr/ADR-012-traffic-governance.md) fixes the rates and time budgets.
GatewayGovernance -> GatewayTokenBucket -> Redis Lua checks IP/identity/auth-route
buckets atomically; Sentinel caps still apply locally when Redis fails open.
ListingHotKeys/OfferHotKeys are per-instance UUID parameter limits, independent of
DB authority. PublicationService -> TradeClient -> TradeAuthorityGuard applies
bounded concurrency and the breaker around HTTP only, then the existing claims
store a confirmed result or retain the frozen UNCERTAIN command with 503.

Why cache Redis? Its evictable space isolates denylist writes; this deliberately
makes admission best-effort rather than an authentication guarantee. Why 503 for
a breaker? A blocked critical command is never reported as successful, and the
same-key recovery protocol already handles uncertainty. Why no HTTP retries?
One bounded attempt keeps the budget predictable; callers keep their idempotency
key and asynchronous outbox retries retain their existing event IDs.
