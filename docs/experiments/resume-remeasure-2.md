# Resume re-measurement, round 2: realistic baselines

Round 1 ([resume-remeasure.md](resume-remeasure.md)) left three numbers an interviewer
would doubt:

- The cache was called in-process with 128 hot keys, so it showed "DB queries −99.9%" and
  "≥ 400k reads/s".
- The PostgreSQL geo query had no spatial index.
- Governance was only ever compared on its own terms.

This round replaces each with an intuitive baseline under realistic conditions. Only
harness code, test code, test-only configuration and docs changed. No production code
changed. Raw data is in [results/resume-remeasure-2/](results/resume-remeasure-2/).
Values are median (min–max) over 3 repetitions unless stated.

## Headline numbers

| # | Metric | Baseline | Optimised | Change | Conditions |
|---:|---|---:|---:|---:|---|
| 1 | DB queries per 1,000 detail reads | A (no cache): 1,000 | B (Redis cache-aside): 311; E (production L1+L2): 321 | **−69% / −68%** | Real HTTP, 50,000 listings, Zipf 0.99, writes = 1% of requests. Open loop at 4,000 reads/s. Redis with equal resources to PG. |
| 2 | Same, E vs the intuitive cache B | B: 311 | E: 321 | **+3% (no reduction)** | Same as row 1. With production Redis limits: 321 vs 353 (+10%). |
| 3 | Highest rate with P99 ≤ 100 ms | A: 8,000/s (8k–14k) | B: 4,000/s (4k–10k); E: 6,000/s (4k–8k) | **No cache group beats A** | Equal resources. Production limits: A 10,000 (10k–14k), B 4,000 (2k–14k), E 8,000 (4k–8k). Ranges overlap. |
| 4 | P99 at 4,000 reads/s | A: 1.23 ms | B: 1.65 ms; E: 2.80 ms | **+34% / +128% (worse)** | Equal resources, open loop |
| 5 | Listing CPU per read at 4,000/s | A: 141 µs | B: 167 µs; E: 200 µs | **+18% / +41%** | cgroup CPU of the service container over the step |
| 6 | Redis commands per read | B: 1.33 | E: 10.99 | **8.3×** | Includes commands run inside Lua scripts |
| 7 | Browse/detail P99 during a publish storm with Trade slow | timeouts only: 2,509 ms | full governance: 14 ms | **−99%** | Storm of 120 publishes/s for 8 s, Trade 1.2 s. Both arms: 100% browse/detail success. |
| 8 | Same storm: storm-publish success / unrelated offer+trade success | timeouts only: 90.7% / 100% | governance: 9.9% / 28.1% | **−81 pp / −72 pp** | Same run as row 7. The gateway's shared write limit rejects unrelated writes with 429. |
| 9 | Storm of 60/s, Trade 1.2 s: storm-publish success | timeouts only: 100% | governance: 19.2% | **−81 pp (worse)** | Browse/detail P99 30 → 18 ms |
| 10 | Hung Trade (2 s > 1.5 s timeout), storm 60/s: browse/detail P99 | timeouts only: 99 ms | governance: 18 ms | **−82%** | Publishes fail in both arms. Offer+trade success 100% → 53%. |
| 11 | 1M-row mixed search P95 | PG, 1,280 MiB, best variant (no spatial index): 895 ms | ES: 23.0 ms | **39× lower** | 8 closed-loop clients, 2 pinned CPUs each, same session |
| 12 | 1M-row mixed search reads/s | PG: 25.5 | ES: 694 | **27×** | Same as row 11 |
| 13 | Test-only cube/earthdistance GiST index, 1M geo query P50 | PG without it: 728 ms | PG with it: 3,723 ms | **5.1× slower** | The index cannot prune (see §3). Mixed reads/s 25.5 → 6.1. |

Rows 1, 7 and 11–12 are the defensible positive results. Rows 2–6, 8–9 and 13 are
negative or trade-off results and stay in this record.

## What changed versus round 1

| | Round 1 | Round 2 |
|---|---|---|
| Cache path | In-process `ListingService.get`, two contexts in one JVM | Real HTTP `GET /api/v1/listings/{id}` to the Listing service in its own container |
| Load generator | Threads in the same JVM | Separate JVM in its own container, pinned to other CPUs, open loop, ≤ 100 connections |
| Catalogue / popularity | 128 listings, Zipf 1.2 | 50,000 listings, Zipf 0.99 (YCSB's default constant) |
| Writes | 10 commits/s on 16 keys | 1% of requests, keys drawn from the same Zipf distribution |
| Ladder | Capped at 400k (generator choice) | Climbs until the group fails. No cap below a group's limit. |
| Redis | 1 CPU-free container, 8 MB | Two configurations: production limits, and equal to PG (2 CPUs, 384 MiB) |
| Governance baseline | Not compared | Timeouts only (`marketplace.governance.enabled=false`) |
| Search geo | No spatial index | Test-only GiST index plus a rewritten geo query |

## 1. Cache over real HTTP

### Setup

Everything runs in Docker with cpusets on the 10-CPU Docker VM. The harness is
`marketplace-listing/.../T3HttpIT.java` (profile `t3-http`).

| Component | CPUs | Memory | Notes |
|---|---|---|---|
| Listing service | 0,1 | 384 MiB | Real `ListingApplication` from the built classes. Server-lite JVM flags: `-Xmx160m`, SerialGC, `ActiveProcessorCount=2`. Tomcat 50 threads, Hikari 5, Redisson timeout 300 ms with 0 retries and pool 64. Governance (hot keys) off. |
| PostgreSQL 17 | 2,3 | 384 MiB | `shared_buffers=64MB`, `pg_stat_statements` |
| Redis 7.4, production limits | 4 | 16 MiB | `maxmemory 8mb allkeys-lru` (server-lite) |
| Redis 7.4, equal resources | 4,9 | 384 MiB | `maxmemory 256mb allkeys-lru` |
| Generator (`T3HttpLoad`, own JVM) | 5–8 | 1 GiB | Open loop, latency from the intended start. At most 100 HTTP/1.1 connections, like a proxy's upstream pool; waiting for a connection counts as latency. |

The generator calls Listing directly. No gateway is in the path, so no gateway rate
limit applies. Groups:

| Group | Code path |
|---|---|
| A | PostgreSQL on every read |
| B | Redis cache-aside with a 5 s TTL plus delete on write. This is the T3 test variant. Its TTL equals E's L2 maximum, so both stay inside the same 7 s staleness promise. |
| E | Production ADR-010 code, unchanged |

A and B use T3's test-only cache variants, and all groups carry T3's counting
wrappers. Writes go to a test-only `/t3/write/{id}` endpoint in the service JVM. It runs
T3's fixture UPDATE plus the real after-commit cache hook.

Each group is restarted, reseeded and flushed, then warmed for 20 s and discarded. The
ladder then runs 1k, 2k, 4k, 6k, 8k, 10k, 12k, 14k, … reads/s, each step being 10 s of
warm-up plus 20 s measured. A step passes if four conditions hold:

- every read due in the window completes;
- 0 errors;
- the generator's connection queue never exceeds 4,000;
- P99 ≤ 100 ms.

The group order rotates per repetition.

### Results at a common rate (4,000 reads/s, median of 3)

| Config | Group | P50 ms | P95 ms | P99 ms | SELECT / 1k reads | hit % (1 − SELECT/read) | Redis cmds / read | Redis evictions / step | Listing CPU cores |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| equal | A | 0.35 | 0.42 | 1.23 | 1,000 | 0 | 0 | 0 | 0.56 |
| equal | B | 0.37 | 0.58 | 1.65 | 311 | 68.9 | 1.33 | 0 | 0.66 |
| equal | E | 0.34 | 1.11 | 2.80 | 321 | 67.9 | 10.99 | 0 | 0.79 |
| production | A | 0.35 | 0.43 | 1.48 | 1,000 | 0 | 0 | 0 | 0.57 |
| production | B | 0.36 | 0.69 | 2.61 (1.79–355.99) | 321 | 67.9 | 1.34 | 20,801 | 0.66 |
| production | E | 0.33 | 1.09 | 3.21 | 353 | 64.7 | 11.24 | 26,454 | 0.81 |

Every step for both configurations is in
[cache-http/tables.md](results/resume-remeasure-2/cache-http/tables.md) and
[cache-http-equal/tables.md](results/resume-remeasure-2/cache-http-equal/tables.md).
SELECT counts come from `pg_stat_statements` (the mapper's `find` statement) at
the window boundaries.

### Highest sustained rate (P99 ≤ 100 ms)

| Config | A | B | E |
|---|---|---|---|
| production limits | 10k, 14k, 10k → **10,000** | 4k, 14k, 2k → **4,000** | 4k, 8k, 8k → **8,000** |
| equal resources | 14k, 8k, 8k → **8,000** | 10k, 4k, 4k → **4,000** | 6k, 4k, 8k → **6,000** |

The failing steps are not gradual saturation. P50 stays at 0.3–0.4 ms while P99 jumps to
300–800 ms. Every group, A included, hits these stalls once the service's CPUs are busy.
The highest sustained rate is therefore noisy. Its spread is wider than the differences
between groups. The fixed-rate rows and CPU per read are the stable comparison.

### Diagnosis: why the caches do not beat PostgreSQL here

Evidence comes from a 1-repetition diagnosis pass with 1 s samples and one thread dump
per step ([cache-http-diagnose/](results/resume-remeasure-2/cache-http-diagnose/)):

- **The shared bottleneck is the Listing JVM's 2 pinned CPUs.**
  - At every failing step, the service container used 1.7–1.9 cores and Tomcat had
    50/50 threads busy.
  - Serial GC took 1.9–2.5 s per ~35 s step.
  - Redis never used more than 0.46 of its core.
  - The generator used at most 3.3 of its 4 cores. Its dispatch lag at the failing
    steps was 2–15 ms; one production step (E 6k, rep 1) reached 76 ms, when the
    generator also hit its 4,000-request queue cap.
  - The gateway's Lettuce queue cap (256, `REJECT_COMMANDS`) is not on this path.
    Listing uses Redisson.
- **A primary-key lookup on an in-memory PostgreSQL table is cheap.** The 50,000 rows
  stay in memory. A read via JDBC costs about 141 µs of service CPU, most
  of it HTTP and JSON serialisation. B adds a Redis round trip plus JSON parse
  (167 µs). E adds ADR-010's protocol: about 11 Redis commands per read, Lua scripts, a
  Redisson rebuild lock and version fences, for 200 µs. On a CPU-bound service the
  cheapest path wins.
- **The hit rate is about 68% for both caches, and equal resources barely changed it.**
  - With production limits, the 8 MB Redis held a fraction of the working set:
    20k–66k evictions per step.
  - With equal resources there were no evictions, yet hit rates rose only about
    1–4 points.
  - The cap is therefore the 5 s L2 freshness bound. Most of a 50,000-key Zipf 0.99
    tail is not re-read within 5 s. The 1% Zipf-chosen writes also invalidate hot
    keys.
  - E's 1 s L1 saves Redis calls for hot keys but not DB queries: its L1 never
    outlives the L2 entry. So E does not reduce DB queries below B.
- **Why failures look like stalls.** Redisson's 300 ms timeout with 0 retries turns
  short CPU saturation into ~300 ms tails, followed by a DB fallback that adds work.
  The thread dump at B 12k showed 16 of 50 workers waiting on Redisson futures. At A
  12k, 4 workers waited for a Hikari connection; the pool has 5.

**Conclusion:** caching cuts DB queries by about 68–69%, which matters when the database
is shared or remote. On this service it does not raise throughput or lower latency. E's
consistency protocol costs 41% more CPU per read than direct PostgreSQL and 8× B's
Redis commands, and it buys no DB reduction over B in this workload. The original
T3 showed what it buys: no stale retained data after a delayed backfill.

### Finding: E returned HTTP 500 when its rebuild lock was evicted (fixed on `main` after this run)

- **Observed:** with production Redis limits, each of the 3 repetitions returned
  exactly one HTTP 500 from E (at 6k or 10k reads/s). Each one logged
  `java.lang.IllegalMonitorStateException: attempt to unlock lock, not locked by
  current thread` from Redisson's `RedissonBaseLock.unlockAsync0` (in the local
  `listing-E-*.log` files, which are not committed because they hold local paths).
  The equal-resources run, with 0 evictions, had none.
- **Likely cause:** `ListingDetailCache.load` holds the Redisson rebuild lock and
  unlocks it in `finally` with `if (lock.isHeldByCurrentThread()) lock.unlock();`. It
  catches only `RedisException`. Under `allkeys-lru` with an 8 MB limit, the lock key
  can be evicted between the check and the unlock. Redisson then throws
  `IllegalMonitorStateException`, which is not a `RedisException`, so it escapes as a
  500. This is an inference from the logs and the eviction counts. Lease expiry (3 s) is
  less likely, because no request took longer than about 1.2 s.
- **Reproduce:** `scripts/resume-remeasure.sh cache-http -Dt3h.groups=E
  -Dt3h.rates=6000,10000 -Dt3h.repeats=3` with the default (production) Redis limits,
  then search the saved `listing-E-*.log` for `IllegalMonitorStateException`. In the
  formal run, each repetition had one 500 in a step of 116k–198k reads.
- **Fix:** commit 2faa75c (merged to `main` separately) treats the unlock as
  best-effort and also catches `IllegalMonitorStateException`, with the regression test
  `ListingCacheProtocolTests.rebuildLockEvictedBeforeUnlockStillReturnsTheListing`
  (it deletes the lock key before unlock). The numbers in this document predate the fix
  and were not re-measured.
  - Still open: keep lock and fence keys out of LRU eviction, for example a separate
    Redis instance or `volatile-*` with TTL-less payloads.

## 2. Governance against a timeouts-only baseline

### Setup

The existing T5 harness, unchanged except for a new `storm:<publishes/s>:<Trade
delay ms>` fault ([governance/](results/resume-remeasure-2/governance/)):

- Two Listing JVMs, one Trade JVM and one gateway run as host processes from the
  packaged jars, with server-lite flags, Tomcat 50 and Hikari 5.
- Real JWT and real gateway admission.
- The mixed background load is 40 ops/s: 30% browse, 40% detail, 10% offer, 10% trade
  flow, 10% publish.
- During the 8 s fault, a publish storm runs while a relay delays Trade's authority
  call.
- **Baseline** = `marketplace.governance.enabled=false`. Timeouts stay on: gateway
  3.5 s, Listing→Trade 1.5 s read, Redis 300 ms.
- **Optimised** = full governance: gateway token buckets and Sentinel category caps
  (writes 50/s), Listing hot keys, Listing→Trade bulkhead (8 per instance) and
  slow-call breaker.

Each cell has 3 repetitions, with the arm order alternating per repetition. All 24
runs passed the correctness audit with 0 violations.

### Scenarios tried (all reported)

| Scenario | Class during the fault | Timeouts only: success / P99 | Governance: success / P99 | Listing Tomcat busy max (off → on) |
|---|---|---|---|---|
| storm 20/s, Trade 1.2 s | browse+detail | 100% / 43 ms | 100% / 20 ms | 19 → 9 |
| | storm publish | **100%** / 1,256 ms | 48.4% / 1,239 ms | |
| | offer+trade | 100% / 79 ms | 100% / 81 ms | |
| storm 60/s, Trade 1.2 s | browse+detail | 100% / 30 ms | 100% / 18 ms | 43 → 10 |
| | storm publish | **100%** / 1,243 ms | 19.2% / 1,228 ms | |
| | offer+trade | 100% / 45 ms | 64.1% / 42 ms | |
| storm 120/s, Trade 1.2 s | browse+detail | 100% / **2,509 ms** | 100% / **14 ms** | **50 → 10** |
| | storm publish | 90.7% / 3,510 ms | 9.9% / 1,222 ms | |
| | offer+trade | 100% / 56 ms | 28.1% / 36 ms | |
| storm 60/s, Trade 2 s (hung, > 1.5 s timeout) | browse+detail | 100% / **99 ms** | 100% / **18 ms** | **50 → 9** |
| | storm publish | 0% / 1,602 ms | 0% / 1,516 ms | |
| | offer+trade | 100% / 39 ms | 53.1% / 51 ms | |

Full per-class tables, including 429 and 5xx shares:
[governance/tables.md](results/resume-remeasure-2/governance/tables.md).

### Reading

- Governance helps only when the slow dependency fills Listing's Tomcat pool. That
  happened at 120 publishes/s with Trade at 1.2 s, or with a hung Trade. In those cases
  it kept browse/detail P99 at 14–18 ms instead of 0.1–2.5 s. Without it, reads still
  succeeded (the gateway's 3.5 s budget was not reached), but they queued behind
  publishes.
- In every scenario it costs write goodput:
  - The bulkhead and breaker fail publishes fast (503).
  - The gateway's single write category cap (50/s) sheds storm publishes with 429.
  - The same cap also sheds **unrelated offers and trades**: their success fell to
    28–64%.
- At 20 and 60 publishes/s the timeouts-only baseline is strictly better for users:
  every publish completed. Governance rejected 52–81% of them, while read P99 improved
  only from 30–43 ms to 18–20 ms.
- An honest summary of governance: it protects read latency under dependency-induced
  thread exhaustion. It does that by shedding writes, including writes that would have
  succeeded. A per-route write limit, or a bulkhead without the shared gateway cap,
  might keep the protection with less collateral. That was not tested.

## 3. Search with a test-only spatial index

### Setup

T4 harness at 1,000,000 rows, PG with the same 1,280 MiB memory as ES:
`shared_buffers=320MB`, `effective_cache_size=960MB`, cpusets PG 2,3 and ES 4,5.
The test-only additions in `T4Experiment.java` (`-Dt4.geoIndex=true`) are:

- extensions `cube` and `earthdistance`;
- an IMMUTABLE `t4_suburb_earth(suburb)` function, built from the pinned centroid
  table;
- `CREATE INDEX ... USING gist (t4_suburb_earth(suburb)) WHERE NOT archived`
  (built in 9.3 s, 100.5 MB);
- a rewritten geo query with an `earth_box` filter, an `earth_distance` radius and a
  KNN `ORDER BY <->, id`.

The first page of the rewritten query was asserted identical to PgBaseline's before
measuring. Runs: `pg` (PgBaseline unchanged), `pg-geo` (geo query rewritten, default
plan cache), `pg-geo-custom` (plus `force_custom_plan`) and `es`. There were 3 reps,
the order rotated per rep, and the window was 20 s with 8 clients.

### Results (median of 3)

| Run | Mixed P50 / P95 / P99 ms | Mixed reads/s | text-newest P95 | filters-newest P95 | geo-distance P50 / P95 |
|---|---|---:|---:|---:|---|
| es | 10.16 / 23.03 / 27.97 | 694 | 14.85 | 14.32 | 18.16 / 26.37 |
| pg | 199.28 / 894.83 / 1,062.57 | 25.5 | 52.00 | 409.64 | 728.14 / 1,033.83 |
| pg-geo | 46.72 / 4,039.58 / 4,379.97 | 6.1 | 43.00 | 66.64 | 3,723.14 / 4,220.00 |
| pg-geo-custom | 43.97 / 3,989.79 / 4,255.72 | 6.3 | 42.98 | 67.15 | 3,736.96 / 4,248.93 |

### Why the spatial index made it worse

- A listing's location is its suburb centroid. There are only 6 centroids, and the
  query's 5 km radius covers all of them.
- The GiST bitmap therefore matched 972,973 rows, which is nothing to prune. The planner
  still ANDed it with the full-text bitmap
  ([plan](results/resume-remeasure-2/search-geo/pg-geo-plan-1000000.json)).
- The plan still reads about 74.6k heap blocks and sorts 155,676 matches. A single
  custom execution took 761 ms, against 186 ms without the spatial index in round 1.
- KNN ordering cannot help either. A sixth of the rows tie at distance 0, and the
  keyset order needs `(distance, id)`.
- A spatial index pays off only when locations are distinct or the radius is selective.
  This dataset has neither, so the fair statement is:
  > PostgreSQL's geo query is not slow for lack of a spatial index; it is slow because
  > the text filter plus a 155k-row distance sort needs most of the heap.
- A covering design (stored tsvector, `(suburb, id)` ordering per centroid, or PostGIS
  with real coordinates) was not tested.
- The `filters-newest` improvement in `pg-geo*` (P95 410 → 67 ms) is a plan-cache side
  effect, not the spatial index. Those runs made far fewer executions per connection, so
  most stayed on custom plans: 19 custom and 2 generic in rep 1, against about 110
  generic for `pg`. Round 1 showed the same filters fix with `force_custom_plan`.

PG without the spatial index reproduced round 1 closely (P95 895 vs 901 ms, 25.5 vs
25.1 reads/s). ES gave 694 reads/s here against 845 in round 1 with identical
settings. Compare only within a session.

## Exact commands

```sh
# Cache over HTTP: production limits, then equal resources, then the diagnosis pass
RESULT_ROOT=resume-remeasure-2 scripts/resume-remeasure.sh cache-http -Dt3h.repeats=3
RESULT_ROOT=resume-remeasure-2 scripts/resume-remeasure.sh cache-http-equal -Dt3h.repeats=3 \
  -Dt3h.redisCpus=4,9 -Dt3h.redisMemMiB=384 -Dt3h.redisMaxmemory=256mb
RESULT_ROOT=resume-remeasure-2 scripts/resume-remeasure.sh cache-http-diagnose -Dt3h.repeats=1 \
  -Dt3h.groups=A,B,E -Dt3h.rates=4000,8000,12000 -Dt3h.diagnose=true
# Governance
RESULT_ROOT=resume-remeasure-2 scripts/resume-remeasure.sh governance \
  --faults=storm:20:1200,storm:60:1200,storm:120:1200,storm:60:2000 --repeats=3
# Search
RESULT_ROOT=resume-remeasure-2 scripts/resume-remeasure.sh search-geo -Dt4.scales=1000000 -Dt4.seconds=20 \
  -Dt4.runs=pg,pg-geo,pg-geo-custom,es -Dt4.repeats=3 -Dt4.pgMemoryMiB=1280 -Dt4.pgSharedBuffers=320MB \
  -Dt4.pgEffectiveCacheSize=960MB -Dt4.faults=false -Dt4.solo=false -Dt4.visibility=false -Dt4.geoIndex=true
CACHE_DIR=cache-http python3 scripts/resume-remeasure-2-report.py cache-http   # also cache-http-equal
python3 scripts/resume-remeasure-2-report.py governance search-geo
```

Each run's `run.txt` records:

- the command;
- UTC start and end;
- load average at start and end;
- kernel sleep and wake times;
- Docker settings;
- co-resident containers.

`observer.txt` samples foreign containers and the busiest host processes every 15 s.

## Environment and run conditions

- Apple M5, 10 logical CPUs, 24 GiB, macOS 26.7.3.
- Docker 29.6.1. The VM has 10 CPUs and 7.75 GiB.
- JDK 21.0.13. PostgreSQL 17.12, Redis 7.4.12, Elasticsearch 8.17.4.

| Run | UTC | Load at start (1/5/15 min) | Foreign activity |
|---|---|---|---|
| cache-http (production limits) | 16:51–17:24 | 3.58 / 3.51 / 3.42 | Idle LeapAshore DB and Redis only |
| cache-http-diagnose | 17:24–17:30 | 3.62 / 4.03 / 4.13 | Same |
| cache-http-equal | 20:52–21:23 | 2.26 / 1.84 / 1.74 | Same |
| governance | 21:26–21:51 | 1.80 / 2.44 / 2.70 | Same |
| search-geo | 21:53–22:02 | 2.82 / 2.44 / 2.48 | Same |

No run saw a sleep or wake (`kern.waketime` unchanged) or a foreign pytest run. A
monitor once flagged "pytest", but it was matching its own command line. Every run used
`caffeinate`.

## Failures and reruns

1. **HTTP cache attempt 1 (discarded).** The generator opened a new connection per
   concurrent request. Bursts overflowed Tomcat's accept backlog, and SYN retransmits
   produced about 1 s tails at only 0.4 CPU cores (B "failed" at 2,000/s). The fix caps
   the generator at 100 connections, like a proxy pool, with the client-side wait
   counted. The aborted data was not committed.
2. **Two pilot starts failed with `ClassNotFoundException`.** Docker Desktop bind mounts
   intermittently hid class files. The classpath is now copied into the containers.
3. **The search pilot failed once.** PG 17 builds indexes with a restricted
   `search_path`, and `ll_to_earth` was not found. The test function now pins
   `search_path`.
4. A marketplace dev stack from another worktree was up, idle, during the HTTP pilots
   only. It was gone before the formal runs.
5. **No formal run was rerun.** Results are kept as measured, including the noisy
   highest-rate cells.

## Limits

- **Single-node laptop setup.** The service has 2 CPUs and server-lite pools, and
  everything is local Docker networking. A remote or shared database would make
  caching more valuable; that was not measured.
- **The highest-rate metric is noisy** because of stall cliffs. The rows at a fixed rate
  and the CPU per read are the stable comparisons.
- **The cache groups' TTLs are fixed by the 7 s staleness promise.** A longer TTL would
  raise B's hit rate but break that promise. A larger L1 or longer L1 deadline for E was
  not tested.
- **Governance ran with T5's co-located load generator.** The T5 JVMs are host
  processes and not CPU-pinned.
- **The spatial index was tested on this dataset only**, with 6 centroids. Real
  per-listing coordinates and selective radii were not measured.
