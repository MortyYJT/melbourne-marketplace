# Resume re-measurement: unpaced cache comparison and equal-memory PG vs ES

Two earlier experiments could not support a before/after claim:

- **T3 cache** ([t3-cache.md](t3-cache.md)) paced every group to about 171–175 reads/s.
  At that rate no group could show a throughput gain, and E's P99 looked worse than
  direct PostgreSQL.
- **T4 search** ([t4-search.md](t4-search.md)) gave PostgreSQL a 768 MiB container
  while its 1M-row table and indexes were 828 MiB. Elasticsearch had 1,280 MiB, so
  the comparison was not fair. Cached generic plans were also 7–10× slower.

This re-measurement changes only test harness parameters and test code. No
production code changed. All numbers below come from the raw files in
[results/resume-remeasure/](results/resume-remeasure/). Ranges are min–max over
repetitions, and the main value is the median.

## Headline numbers

Every row compares a baseline and an optimised variant measured in the same session,
on the same data, with the same clients, warm-up and machine state.

| # | Metric | Baseline | Optimised | Change | Conditions |
|---:|---|---:|---:|---:|---|
| 1 | Highest open-loop read rate with P99 ≤ 100 ms | A (PG every read): **35,000/s** | E (production L1+L2): **≥ 400,000/s** | **≥ 11×** | Same for uniform and Zipf. 128 listings, 10 writes/s, in-process service calls (no HTTP). 400,000/s is the top ladder step, not E's limit. 3 reps. |
| 2 | Same, P99 ≤ 10 ms | A: **30,000/s** | E: **≥ 400,000/s** | **≥ 13×** | Same as row 1 |
| 3 | Same, P99 ≤ 100 ms, Redis only | A: 35,000/s | B (Redis cache-aside): **60,000/s** | **1.7×** | Same as row 1 |
| 4 | DB SELECTs per 1,000 reads | A: 999.5 | E: **1.2** | **−99.9%** | Open loop at 30,000 reads/s, Zipf. At 5,000/s E needs 6.6 (−99.3%). |
| 5 | P99 at 35,000 reads/s offered | A: 15.5 ms | E: **0.28 ms** | **−98%** | Zipf, open loop. A is near its limit. Uniform: 26.1 → 0.28 ms. |
| 6 | P99 at 5,000 reads/s offered (light load) | A: 0.649 ms | E: 0.725 ms | **+12% (worse)** | Zipf. Uniform: 0.655 → 0.736 ms, also +12%. **No tail-latency gain at light load.** |
| 7 | 1M-row mixed search P95 | PG, equal 1,280 MiB, default plans: **901 ms** | ES: **18.9 ms** | **48× lower** | 8 closed-loop clients, 2 pinned CPUs each, 3 reps, rotated order |
| 8 | 1M-row mixed search reads/s | PG default: 25.1 | ES: **845** | **34×** | Same as row 7 |
| 9 | PG plan-cache fix, 1M mixed P95 | `plan_cache_mode` default: 901 ms | `force_custom_plan`: 991 ms | **+10% (no gain)** | Same as row 7. geo-distance dominates P95 and does not improve. |
| 10 | PG plan-cache fix, 1M filters-newest P95 | default: 409 ms | custom: **76 ms** | **5.4× lower** | Same run. Mixed P50 195.5 → 55.9 ms. Mixed reads/s 25.1 → 30.2 (+20%). |
| 11 | PG plan-cache fix, 100k mixed P95 | default: 64.0 ms | custom: 82.9 ms | **+29% (worse)** | Same run. Reads/s 310 → 235 (−24%). |

For a resume, rows 1, 4, 7 and 8 are the defensible numbers, each with its
conditions. Rows 6, 9 and 11 are negative results and stay in this record.

## Did the conclusions change?

**Cache (T3).** Yes, for capacity and database load. No, for latency at light load.

- Without the pacing cap, caching raises the sustainable read rate (P99 ≤ 100 ms)
  from 35,000/s (A) to at least 400,000/s (C, D, E), and cuts DB SELECTs by more
  than 99%. Once A nears saturation (≥ 30,000 reads/s), E's P99 is far lower than A's.
- At light load (5,000 reads/s) E's P99 is still about 12% worse than direct PG.
  This matches the old T3 finding. Below about 20,000 reads/s, direct PG is already
  sub-millisecond on this local setup, so caching only removes load.
- B (Redis only) helps little. Closed-loop reads/s rise only 5% with 8 clients and
  41% with 32 clients. A Redis GET costs about as much as an indexed PK lookup on
  local Docker. B's sustainable rate is 60,000/s against A's 35,000/s.
- E costs more than the simpler C. Its closed-loop L1-hit throughput is 20–25% lower
  than C's (3.5–3.9M vs 4.6–4.9M reads/s). It also sends 7× more Redis commands per
  read at 30,000/s (73.6 vs 10.4 per 1,000 reads). That is the price of ADR-010's
  version fences and invalidation protocol. T3 shows what they buy in correctness.
- Hit rates are now 99.3–99.99% for C/D/E, against 85.9%/90.6% in T3. The protocol
  did not change. The read:write ratio did: the same 10 writes/s invalidate a much
  smaller share of reads at thousands of reads/s. The PRD's 95% hit target is met
  here from 5,000 reads/s upward. It was not met at 175 reads/s, and that remains true.

**Search (T4).** The conclusion holds, and the gap is now measured fairly.

- With equal memory, PG's 1M data stays in memory. During each 20 s PG run, container
  block reads grew by only 10–20 MB. The old run read 2.4–2.8 GB per 5 s sample.
  PG's own numbers improved against the old run (P95 1,854 → 901 ms, 13.4 → 25.1
  reads/s), but that comparison crosses sessions (see Limits).
- ES is still 48× lower in P95 and 34× higher in reads/s at 1M. The remaining PG cost
  is CPU. geo-distance still touches about 61k heap blocks per execution, now from
  the OS page cache. Its single-execution custom plan takes 186 ms
  ([plan](results/resume-remeasure/search/pg-plan-1000000.json)). Under 8 clients
  on 2 CPUs it queues: per-query P50 575–741 ms.
- `force_custom_plan` fixes the plan regression it targets. filters-newest P95
  improves 5.4× and mixed P50 improves 3.5×. It does not move the mixed P95,
  which geo-distance dominates. At 100k it makes things worse: planning every
  execution costs more than the generic plans lose there.

## Experiment 1: cache groups without the pacing cap

### What changed versus T3

| | T3 (old) | This run |
|---|---|---|
| Load | 8 clients, 40 ms pacing (≤ 200 reads/s) | Closed loop with 8 and 32 clients and no think time, plus an open-loop rate ladder |
| Latency start | Request start | Closed loop: request start. Open loop: **intended** start, so queueing behind a saturated backend counts (no coordinated omission). |
| Warm-up | Seeding reads only | Seeding reads, then 5 s (closed) or 3 s (open) of discarded traffic |
| Window | 6 s, 2 reps | 15 s (closed) or 10 s (open), 3 reps, repetition is the outer loop |
| DB counter | MyBatis interceptor | Same interceptor, plus a `pg_stat_statements` cross-check |
| Raw reads | Every read kept | HdrHistogram per thread. Raw reads would not fit the 768 MiB heap at millions of reads/s. |
| Staleness/faults | Measured | Not measured here; T3's correctness results stand |

Unchanged from T3: groups A–E and their code (`T3Support`), the 128-listing catalogue
and seeding, uniform and Zipf(1.2) key choice, the writer at 10 commits/s over 16 hot
keys, two Listing Spring contexts in one JVM (`-Xmx768m -XX:ActiveProcessorCount=4`),
PG 17 capped at 512 MiB, and Redis 7.4 capped at 16 MiB with maxmemory 8 MB and
allkeys-lru. D is included because it needed no extra code.

### Method

- **Closed loop:** N client threads call `ListingService.get` back to back,
  alternating between the two contexts.
- **Open loop:** 64 worker threads take tickets whose intended start is
  `origin + k / rate`. Latency is measured from the intended start. A step is
  sustained only if three things hold. Every request intended inside the window
  finishes within 2 s after the window closes. No request errors. P99 ≤ 100 ms.
  The ladder is 5k, 10k, 20k, 30k, 35k, 40k, 50k, 60k, 80k, 100k, 200k and 400k
  reads/s. It stops at the first step that fails. The 10 ms column reuses the
  same steps.
- **Hit classes:** a read with any SELECT is a DB read. A read with no SELECT and no
  Redis GET counts as an L1 hit, or as a join on another request's in-flight load.
  The combined hit rate is `1 − DB reads / reads`.
- **SELECTs:** `ListingMapper.find` calls inside the window, counted by the
  interceptor. `pg_stat_statements` agrees within 0.8% in every cell with at least 1,000 SELECTs.
- **Redis commands:** change in `INFO total_commands_processed`, minus the probe
  itself.
- **Errors:** recorded, not asserted. All 364 cells had **0** read errors and
  **0** write errors.

Full per-cell tables: [cache/tables.md](results/resume-remeasure/cache/tables.md).

### Closed loop (no think time), median of 3

| Group | Dist | reads/s, 8 clients | reads/s, 32 clients | P99 ms, 32 clients | vs A, 32 clients | SELECT/1k reads, 32 clients | Redis cmds/1k reads, 32 clients |
|---|---|---:|---:|---:|---:|---:|---:|
| A | uniform | 31,270 | 37,996 | 2.566 | 1.00× | 1,000.0 | 0.0 |
| A | zipf | 30,901 | 38,141 | 2.509 | 1.00× | 1,000.0 | 0.0 |
| B | uniform | 32,824 | 53,652 | 1.071 | 1.41× | 0.9 | 998 |
| B | zipf | 32,817 | 53,582 | 1.067 | 1.40× | 1.1 | 999 |
| C | uniform | 4,639,769 | 4,893,048 | 0.002 | 129× | 0.1 | 0.45 |
| C | zipf | 4,672,044 | 4,892,974 | 0.002 | 128× | 0.1 | 0.39 |
| D | uniform | 4,616,037 | 4,963,098 | 0.002 | 131× | 0.0 | 0.19 |
| D | zipf | 4,616,627 | 4,927,754 | 0.002 | 129× | 0.0 | 0.19 |
| E | uniform | 3,515,924 | 3,900,063 | 0.004 | 103× | 0.0 | 0.80 |
| E | zipf | 3,655,295 | 3,925,684 | 0.003 | 103× | 0.0 | 0.76 |

The C/D/E closed-loop figures measure an in-process Caffeine hit: about 1–4 µs,
with no network, HTTP or serialization. They show that the read path leaves the DB.
They are **not** service throughput, and should not be quoted as "3.9M requests/s".

### Open loop: highest sustained rate (per repeat, then median)

| Group | Dist | P99 ≤ 100 ms | median | P99 ≤ 10 ms | median |
|---|---|---|---:|---|---:|
| A | uniform | 35k, 35k, 35k | 35,000 | 30k, 30k, 20k | 30,000 |
| A | zipf | 35k, 35k, 35k | 35,000 | 30k, 30k, 30k | 30,000 |
| B | uniform | 60k, 50k, 60k | 60,000 | 40k, 50k, 40k | 40,000 |
| B | zipf | 60k, 60k, 50k | 60,000 | 30k, 50k, 50k | 50,000 |
| C, D, E | both | ≥ 400k in all 3 | ≥ 400,000 | ≥ 400k in all 3 | ≥ 400,000 |

At 40k reads/s, A's P99 jumps to 0.84–1.0 s, because the backlog grows without
bound. B fails at 80k: its P99 exceeds 3 s and requests do not finish. B's median P99 at
60k was 79 ms (uniform) and 97 ms (Zipf), just inside the bound.

### Open loop: same offered rate (Zipf, median of 3)

| Offered reads/s | A P99 ms | B P99 ms | C P99 ms | E P99 ms | A SELECT/1k | E SELECT/1k | E combined hit % | E Redis cmds/1k |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 5,000 | 0.649 | 0.664 | 0.748 | 0.725 | 999.4 | 6.6 | 99.34 | 389.8 |
| 10,000 | 0.646 | 0.627 | 0.549 | 0.566 | 999.9 | 3.4 | 99.66 | — |
| 20,000 | 0.680 | 0.639 | 0.383 | 0.393 | 999.8 | 1.7 | 99.83 | — |
| 30,000 | 5.280 | 1.133 | 0.400 | 0.405 | 999.5 | 1.2 | 99.88 | 73.6 |
| 35,000 | 15.507 | 1.340 | 0.274 | 0.280 | 999.9 | 1.0 | 99.90 | — |
| 40,000 | 1,018.692 (fails) | 2.204 | 0.203 | 0.209 | — | 0.9 | 99.91 | — |

Uniform rows are in [tables.md](results/resume-remeasure/cache/tables.md) and
match within a few percent, except that A's uniform P99 at 35k is 26.1 ms.

## Experiment 2: PostgreSQL vs Elasticsearch at equal memory

### What changed versus T4

| | T4 (old) | This run |
|---|---|---|
| PG container | 768 MiB, shared_buffers 128 MB, effective_cache_size default (4 GB) | **1,280 MiB** (same as ES), **shared_buffers 320 MB** (25%), **effective_cache_size 960 MB** (75%) |
| PG /dev/shm | 256 MiB | 256 MiB (unchanged) |
| ES | 1,280 MiB, 512 MiB heap | unchanged |
| CPUs | PG cpuset 2,3, ES cpuset 4,5, no CFS quota | unchanged |
| Runs per scale | pg, es, pg-serial, 1 each | **pg** (default plan cache), **pg-custom** (`ALTER ROLE … SET plan_cache_mode=force_custom_plan`, fresh pool connections), **es**; **3 reps**, order rotated per rep |
| Scales | 10k, 100k, 1M | 100k, 1M |
| Not rerun | | solo single-client loop, visibility, CDC faults |

Everything else is T4's harness. That includes the deterministic data, the three
query cases, 8 closed-loop clients, 5 s warm-up, a 20 s window, an 8-connection
read-only Hikari pool evicted before each PG run, and the full-data reconciliation
before measuring. The reconciliation reported 0 missing, 0 extra and 0 changed at
both scales. The first three pages matched across engines at both scales. The
table and indexes take 869 MB at 1M rows (`pg_total_relation_size`); ES uses
202 MB of store.

### Results, median (min–max) of 3

| Rows | Run | P50 ms | P95 ms | P99 ms | reads/s | errors | plan types (geo / filters) |
|---:|---|---:|---:|---:|---:|---:|---|
| 100,000 | es | 2.93 (2.89–3.39) | 4.96 (4.78–7.52) | 7.04 (6.45–11.25) | 2,568 (2,059–2,627) | 0 | — |
| 100,000 | pg | 14.33 (14.10–14.38) | 64.04 (59.32–69.39) | 74.98 (67.78–79.10) | 310 (309–311) | 0 | mostly generic |
| 100,000 | pg-custom | 18.02 (18.01–18.08) | 82.87 (82.83–83.00) | 118.96 (116.75–120.38) | 235 (235–235) | 0 | custom only |
| 1,000,000 | es | 8.41 (8.38–8.47) | 18.90 (18.86–19.13) | 22.96 (22.82–23.15) | 845 (845–847) | 0 | — |
| 1,000,000 | pg | 195.53 (192.46–197.11) | 901.22 (878.02–917.40) | 1,080.92 (1,072.43–1,144.82) | 25.1 (24.8–25.5) | 0 | ~110–123 generic, 40 custom |
| 1,000,000 | pg-custom | 55.90 (54.89–56.04) | 991.03 (990.18–1,003.08) | 1,079.93 (1,077.06–1,105.11) | 30.2 (30.1–30.5) | 0 | custom only |

Per query, P50 / P95 ms, 1M rows:

| Run | text-newest | filters-newest | geo-distance |
|---|---|---|---|
| es | 6.33 / 12.24 | 6.39 / 12.17 | 14.72 / 21.85 |
| pg | 31.78 / 50.95 | 195.53 / 408.89 | 740.95 / 1,049.97 |
| pg-custom | 36.03 / 51.99 | 55.03 / 76.01 | 575.06 / 1,068.07 |

Single-execution EXPLAIN ANALYZE at 1M (one warm run each). Custom / generic:
text 6.3 / 287.5 ms, filters 8.8 / 41.5 ms, geo 185.9 / 627.8 ms. The old run
measured 6.9 / 430.8, 11.1 / 114.4 and 313.7 / 2,272.7 ms.
More memory shrank the generic-plan penalty, but did not remove it.

Full tables: [search/tables.md](results/resume-remeasure/search/tables.md).

## Exact commands

From the repository root with JDK 21 and Docker Desktop:

```sh
# Experiment 1 (about 87 min for 3 reps on this machine)
scripts/resume-remeasure.sh cache -Dt3.groups=A,B,C,D,E -Dt3.distributions=uniform,zipf \
  -Dt3.clients=8,32 -Dt3.repeats=3 -Dt3.warmupSeconds=5 -Dt3.seconds=15 \
  -Dt3.openRates=5000,10000,20000,30000,35000,40000,50000,60000,80000,100000,200000,400000 \
  -Dt3.openWarmupSeconds=3 -Dt3.openSeconds=10 -Dt3.p99BoundMs=100
# Redo selected repetitions (same seeds) into a separate directory:
scripts/resume-remeasure.sh cache-rep1-rerun <same flags> -Dt3.repeatList=1

# Experiment 2 (about 11 min)
scripts/resume-remeasure.sh search -Dt4.scales=100000,1000000 -Dt4.seconds=20 \
  -Dt4.runs=pg,pg-custom,es -Dt4.repeats=3 -Dt4.pgMemoryMiB=1280 \
  -Dt4.pgSharedBuffers=320MB -Dt4.pgEffectiveCacheSize=960MB \
  -Dt4.faults=false -Dt4.solo=false -Dt4.visibility=false

python3 scripts/resume-remeasure-report.py   # writes cache/tables.md and search/tables.md
```

`scripts/resume-remeasure.sh` wraps Maven in `caffeinate`. It records the start
and end load average, kernel sleep/wake times, Docker settings and co-resident
containers in `run.txt`. Every 15 s it logs foreign containers and the busiest
host processes to `observer.txt`, with process names reduced to java, python, docker,
docker-vm and other (the committed files were reduced the same way after the runs). The harness code is
`marketplace-listing/.../T3ThroughputIT.java` (profile `t3-throughput`). The T4 knobs
are in `marketplace-search/.../T4Experiment.java`. Their defaults reproduce the
original T4 run.

## Environment

- Apple M5, 10 logical CPUs, 24 GiB RAM, macOS 26.7.3 (arm64).
- Docker 29.6.1. The VM has 10 CPUs and 7.75 GiB.
- JDK 21.0.13. PostgreSQL 17.12, Redis 7.4.12, Elasticsearch 8.17.4.
- The driver/application JVM uses `-Xmx768m -XX:ActiveProcessorCount=4`. It runs
  natively and its CPUs are not limited.
- 1-min host load average at start:
  - Cache attempt 3: 3.66.
  - Rep-1 rerun: 1.94.
  - Search: 5.06. This was residue from a short pilot just before; the CPUs were idle at the start.
- The per-cell `loadavg_1m` column includes this harness's own load. It peaks at
  about 28 during the 400k/s steps.
- Co-resident throughout: two idle LeapAshore containers (`pgvector/pgvector:pg16`
  and `redis:7-alpine`), plus desktop apps.

## Run history: what failed and what was rerun

1. **Cache attempt 1 (discarded).** The Mac idle-slept from 14:06 to 14:21 local
   time (`kern.sleeptime`/`kern.waketime`), and earlier in the unit-test phase.
   Both phases stalled for about 15 minutes. One cell (A, 32 clients) also recorded 7
   read errors, whose cause was not captured, and the harness then asserted zero errors and
   stopped. Fixes: the run
   now uses `caffeinate`, errors are recorded instead of asserted, and sleep/wake
   times are kept in `run.txt`.
2. **Cache attempt 2 (discarded).** A harness bug miscounted the open-loop expected
   tickets by one when the period was not a whole number of nanoseconds (30,000/s).
   Every ladder therefore stopped at 30k. Another worktree also started a full
   local dev stack near the end of the run. Fixed in e71a634.
3. **Cache attempt 3 (kept, rep 1 replaced).** A LeapAshore pytest run from another
   agent overlapped repetition 1:
   - Its python process used CPU at 06:58–07:00 UTC.
   - The LeapAshore DB logged test statements until 07:09:21 UTC.
   - The process was still present at 07:04 UTC.

   Rep 1 ran from 06:56 to about 07:27 UTC. That end time is an estimate from cell
   pacing: 30 cells by 07:04:22, 116 cells per rep. Attempt 3 had no per-cell
   timestamps, so reps 2 and 3 are judged clean from that pacing and from the
   observer log. After 07:00 UTC python no longer appeared among the observer's top-5 CPU processes.

   Rep 1 was rerun with identical flags and seeds from 10:35 to 11:05 UTC, after
   checking that no pytest was running. The observer saw no foreign activity during
   the rerun. The overlapped rep-1 rows are kept in
   `measurements-rep1-overlapped.csv`. `measurements.csv` holds the rerun's rep 1
   plus attempt 3's reps 2 and 3.
4. **Search run.** One run, no reruns. No foreign process or container activity
   during it, and no sleep.

## Limits

- **In-process calls only.** There is no HTTP, JWT, Tomcat or JSON serialization. A
  real endpoint would hit its limit far below the cache's 400k reads/s. That
  number shows the DB is out of the read path, not what the service can serve.
- **The load generator shares the JVM and host CPUs with both Listing contexts.**
  At 200k–400k reads/s the 64 workers are a large part of the load. The 400k
  ceiling is a ladder choice, so "≥ 400k" is a lower bound.
- **Open-loop latency floor is about 0.1–0.7 ms.** It includes the generator's
  wake-up timing (1 ms park slices, then a 50 µs spin). P50 is not monotonic
  across rates for C/D/E, for example 0.025 ms at 40k and 0.18 ms at 50k. That is
  a timing artefact. Differences under about 0.5 ms between groups at the same
  rate are not meaningful.
- **Small catalogue.** 128 hot listings fit entirely in L1 (1,000 entries) and in
  Redis (8 MB). Eviction, a larger catalogue and cold starts were not measured.
  A larger catalogue was skipped because seeding cost per cell would have
  dominated.
- **Hit rates depend on the read:write ratio** (10 writes/s on 16 keys). They do not
  describe production traffic.
- **A's ceiling belongs to this setup.** It reflects the default Hikari pool (10 per
  context, 20 total), local Docker networking and a 512 MiB PG on a laptop. It is
  not a PostgreSQL capacity claim.
- **The ladder stops at the first failed step.** A noisy failure could hide a
  higher passing rate.
- **T4 is closed-loop with 8 clients.** Each run is one achieved load point, not an
  SLO.
- **Do not compare across sessions.** ES ran with unchanged settings and still
  reached 845 reads/s at 1M here, against 577 in the old run, and 2,568 against
  1,226 at 100k. Host conditions drift between sessions. Only same-session
  ratios (rows 7–11) are claims. The old-versus-new PG figures are indicative.
- **PG settings were not tuned.** Only memory and the plan cache mode changed. No
  PostGIS, stored tsvector, or index redesign was tried.
- **Not rerun at equal memory:** T4's single-client solo loop, commit-to-searchable
  visibility and CDC faults.
