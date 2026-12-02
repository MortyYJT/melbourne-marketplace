# M4-00 design proofs

These are isolated tests for [ADR-010](../../adr/ADR-010-listing-cache.md) and
[ADR-011](../../adr/ADR-011-search-cdc.md), not an application module. They are
outside the root reactor and add nothing to shipped JARs or the default build.
Docker is required. The tests fail if Docker is unavailable; no skip is claimed.

From the repository root:

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
./mvnw -B -f docs/experiments/m4-00-poc/pom.xml verify
./mvnw -B -f docs/experiments/m4-00-poc/pom.xml dependency:tree
```

All test data/credentials are disposable Testcontainers defaults. PostgreSQL,
Redis and Elasticsearch use random host ports. ES uses a 512 MiB heap and a
1,280 MiB container limit; security is disabled only for this disposable local
instance. Testcontainers closes the containers; no server or shared local stack
is changed. Temporary offset storage is scoped to the test. A retained search
process will need the persistent volume described in ADR-011.

## What was actually proved

| Test | Real components and assertions |
|---|---|
| `CacheFenceTest` | Redis 7.4.12 + Redisson 3.52.0. Begin a load, populate v1, invalidate at v2, reject the old token and lower revision; allow v2. Delete the fence (models LRU eviction/restart), reject missing state; re-create it and reject the old token (ABA). Reject an aged Redis-side begunAt even with a far-future requested expiry; a fresh begin cannot renew the previous load token. Clamp expiry to Redis now + 5 s. A second test verifies that an equal-version invalidation still publishes JSON, preserving the current token/payload. |
| `CdcSearchTest` | PostgreSQL 17.12 + Debezium Embedded/connector 3.2.4.Final + Elasticsearch server/client 8.17.4 under JDK21. Initial snapshot r:v1, metadata u:v2, Trade-projection-shaped u:v3, archive u:v4. Each ES response precedes markProcessed. Wait for asynchronous slot feedback and assert confirmed_flush_lsn >= v4 source.lsn again after engine close, plus a nonempty persisted offset file. Connector heartbeats are acknowledged in order without ES writes. A v2 write after v4 returns HTTP 409 and the archived v4 document remains. |

The synthetic `listings` table is deliberately reduced to the relevant fields.
It uses the proposed revision trigger and FULL replica identity; a 4,320-character
incompressible description exercises unchanged TOAST values on subsequent updates.
The PoC uses 100 ms offset flush, PostgreSQL status feedback and connector heartbeat
intervals to observe asynchronous slot progress promptly; ADR-011's retained runtime
starts with 1 s offset flush and a 10 s heartbeat. The ES PoC index uses dynamic
mapping; the proposed production strict mapping, centroid dataset and query API
are **not** claimed validated here.

TDD evidence: with an unconditional fill, the Redis test failed at
`pre-invalidation reader must lose ==> expected: <0> but was: <1>`.
The final `fill.lua` passes that same assertion and the other fence cases.
[Observed red output](evidence/red.txt) records the failure; the unsafe version is
not retained as executable code. The review regression first failed because an
equal-version invalidation published nothing; that failure is recorded in the same
file. The deadline test ages the stored Redis fixture rather than sleeping two
seconds; fill still obtains its current time from the real Redis server.

## Results (2026-12-02)

The final run passed **3 tests, 0 failures, 0 errors, 0 skipped**. Exact component
PASS messages, elapsed times and BUILD SUCCESS are in [verify.txt](evidence/verify.txt).
The machine/runtime versions and native arm64 image digests are in
[environment.txt](evidence/environment.txt); the resolved engine, Kafka Connect,
JDBC, Redis and ES libraries are in [dependencies.txt](evidence/dependencies.txt).
The Kafka Connect 3.9.1 libraries are local engine dependencies; **no Kafka broker
was started**. The POM is independent of the application Boot BOM; later production
integration must check its resolved tree again.

## Limits and next checks

This proves protocol primitives, not T3/T4 performance or a complete implementation.
No two-instance Caffeine test, missed pub/sub measurement, Redisson hot-key load,
Redis outage recovery, partial Bulk failure, process crash/restart, durable-offset
replay, full rebuild/alias cutover, least-privilege role, or query correctness is
claimed. Four source snapshots are not a scale benchmark. The seven-second cache
staleness limit is a proposed acceptance bound, not a measured result. M4-01/02
and M4-03/04/05 must test these behaviours before claiming the full protocols.
