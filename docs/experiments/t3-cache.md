# T3: local multilevel-cache experiments

## Scope and environment

This is a functional cache experiment at modest scale, not a production capacity
claim. Two independent Listing Spring application contexts (including separate
Tomcat instances, services, Caffeine caches and Redisson clients) share one JVM,
one PostgreSQL 17 container and one Redis 7.4 container. Calls enter ListingService
in-process: HTTP/JWT and inter-process transport latency are excluded. This meets
the two-instance cache-coherence layout but does not test independent JVM crashes.
Nothing runs on the shared server; no production source behaviour is changed.

The test JVM has a 768 MiB maximum heap and ActiveProcessorCount=4 shared by both
instances. PG is capped at 512 MiB. Redis has the server-lite cache settings:
16 MiB container cap, maxmemory=8mb, allkeys-lru, no persistence. Exact runtime,
OS/architecture, Docker VM CPU/memory and component versions are in
[environment.txt](results/t3-cache/environment.txt). The fixed synthetic catalogue
has 128 AVAILABLE listings, each with a roughly 500-character description.

## Groups: interpretation of PRD T3

The PRD defines the following A–E ladder. Its labels do not specify whether C
already includes request merging; to isolate D's addition, C uses ordinary
get/load/put. The retained E path is unchanged M4-01 production code; A–D are
explicit test-only ablations, not selectable deployment profiles.

| Group | Read path | Invalidation/rebuild |
| --- | --- | --- |
| A | PostgreSQL for every read | No cache; control |
| B | Redis cache-aside, 5 s TTL | After-commit DEL; no version fence |
| C | Caffeine 1 s/1,000 entries + B | DEL + per-instance pub/sub; no single-flight |
| D | C + per-instance request merging | Redisson per-ID rebuild mutex (100 ms wait, 3 s lease), loser L2 recheck; still unversioned |
| E | Production ListingDetailCache/ListingCacheStore | ADR-010 tokens/revisions, deadline/jitter, identity fencing, asynchronous pub/sub registration/reconnect and failure fallback |

B–D use a fixed five-second L2 TTL so the versioned E protocol, including its
jitter/deadline, is the final step. All groups use identical rows, client seeds,
read pacing and write schedules. Supplementary files compare L1/L2 negative-entry
placement and D's mutex against a bounded logical-expiry model; they are not extra
A–E groups. No Bloom filter is retained or benchmarked: false-positive/initialization
behaviour is outside this run.

## Method and counters

Eight sequential clients alternate between both instances. Each client selects
keys uniformly or with Zipf exponent 1.2, using fixed seeds. Each sleeps out a
40 ms request period, so the aggregate ceiling is 200 reads/s. This is closed-loop:
slow requests reduce achieved traffic, and there is no open-loop queue/arrival-delay
measurement. Percentiles include request-local cache/DB waits and injected stalls;
they do not correct coordinated omission or establish maximum sustainable load.
The same configuration runs every group. Baselines run for 6 s twice per
(group, distribution); fault windows run for 12 s, or 14 s for the held backfill.

A single writer alternates instances, targeting 10 commits/s across 16 keys.
The written keys are `ids[1..16]`, i.e. Zipf ranks 2–17: under Zipf(1.2) they receive
47.9% of reads (12.5% under uniform), and each is rewritten about every 1.6 s against a
1 s L1 and 4–5 s L2. About half the hot traffic therefore targets frequently invalidated keys.
It executes a test-fixture metadata UPDATE and the actual after-commit cache hook
in a real Listing transaction. AVAILABLE metadata cannot be edited through the
public API: this controlled SQL writer isolates cache coherence rather than
simulating a valid publish/unpublish business workflow. Each UPDATE's title is
`r-<read_version>`; the DB trigger supplies the corresponding revision. This marker
survives cache serialization (the internal readVersion field is JSON-ignored).
The writer reads pg_xact_commit_timestamp(xmin) after commit, with PG tracking
explicitly enabled. Only one writer updates a row at a time. Every write and read
is retained for independent analysis.

Read finish times use the host UTC clock; PG shares Docker Desktop's host clock.
Times are recorded to milliseconds, so sub-millisecond ordering is unresolved;
start-at-commit millisecond ties are conservatively included as post-start.
The timestamp query, counters and trace allocations add overhead. Statement latency
uses monotonic nanoseconds; the 2 s production query deadline is unchanged.

- **L1/L2 hit fractions:** requests served from each layer divided by all reads.
  A shared in-flight response is recorded separately, not called a completed L1 hit.
  An L2 hit is a request classification, not a hit rate per individual Redis lookup.
- **SELECTs:** actual ListingMapper.find executions, counted by a MyBatis interceptor.
  Writer/control/reconciliation SQL is excluded. Peak SELECTs is the largest
  combined one-second wall-clock bucket, not a continuous sliding maximum.
- **Redis commands:** change in Redis INFO total_commands_processed, subtracting
  the one measurement INFO included in the interval. Includes locks, pub/sub,
  invalidation, background client traffic and fault controls; it is not just GETs.
- **Stale window:** for each stale returned revision, finish time minus the first
  missing committed revision, not merely the latest commit. Otherwise a continuous
  writer would hide persistent old data by repeatedly resetting the clock.
- **Client ordering:** sorted response completions per client/key remember the
  greatest observed revision. We count regressions whose stale window exceeds
  7 s. Both literal all-completion counts and post-commit-start counts are retained.

There are 60 matrix cases: 20 baselines and 40 faults. Two baseline repetitions
provide a range, not a confidence interval; faults have one observation per
(group, distribution). Fixed order, JIT/GC, shared JVM scheduling and other host
activity limit causal/performance interpretation.

## Fault injection and acceptance interpretation

- **Stale backfill:** clear caches, start a read and hold its already-loaded DB
  snapshot before fill. Commit a newer revision, let another request for the same
  client observe it, then release the original read at about 8 s. Other-key writes
  continue. The probe key is not written again, so repeated invalidation cannot
  hide an unfenced backfill. E executes its real Lua fill; no deadline is bypassed.
- **Lost invalidation:** remove only one E instance's message listener, leaving
  the application unaware; C/D ignore that subscriber's signals. Keep the global
  L2 write invalidation active. Restore the listener after the run. A has no cache
  and B no L1, so those runs are fault controls. TTL convergence is measured while
  the listener remains disconnected, not attributed to restoration.
- **Avalanche:** after 2 s, clear both local caches and FLUSHDB. This is a 128-key
  cold start, including lost Redis fences/locks, with concurrent reads/writes.
- **Redis paused:** after 2 s, pause the actual Redis container for a nominal 2 s,
  then unpause it; preserve its contents/connections. SQL writes continue, while
  failed after-commit invalidation falls back to expiry. Docker control time adds
  overhead to the nominal pause interval.

ADR-010's seven-second promise is **cache-added staleness from Listing commit**;
it explicitly permits an already-started read to return its earlier DB snapshot.
The eight-second stall deliberately exposes this distinction even in A. The
literal “no older completion after a newer observation beyond 7 s” criterion can
therefore fail without a stale cache fill. We report that result rather than
filtering it out: `regressions_over_7s` is literal; `postcommit_regressions_over_7s`
excludes requests already started before the first missing commit. The latter
checks retention/serving of old cached snapshots to new requests. No claim of
per-client linearizable completion order is made.

Key-write probes prime a public view, change DB authority to RESERVED without
invalidating that view, and invoke real ListingService PATCH/archive as owner.
Both must reject with LISTING_LOCKED and preserve RESERVED in PG, for each group
and each instance. This tests Listing write guards; Trade authority is not replaced
by this cache harness, and no Trade/MQ component is benchmarked here.

## Results

<!-- RESULTS -->

Formal matrix: **60 cases**, **104,259 reads** and **5,762 committed fixture writes**. All recorded request/write error counters are measured, not literal CSV zeros.

Baseline hit fractions are weighted across two repetitions; other cells are the minimum–maximum of the two run-level values. Latencies are milliseconds.

| Group / distribution | L1 % | L2 % | SELECTs | Redis commands | P50 ms | P99 ms | achieved reads/s |
| --- | ---: | ---: | --- | --- | --- | --- | --- |
| A / uniform | 0.0 | 0.0 | 1042–1062 | 0–0 | 1.236–1.287 | 3.108–3.785 | 172.3–175.0 |
| A / zipf | 0.0 | 0.0 | 1044–1046 | 0–0 | 1.027–1.049 | 2.331–2.444 | 171.3–173.1 |
| B / uniform | 0.0 | 86.7 | 139–141 | 1299–1336 | 0.919–1.127 | 3.379–3.855 | 172.5–175.0 |
| B / zipf | 0.0 | 91.7 | 85–90 | 1256–1259 | 0.822–0.876 | 2.814–2.986 | 173.0–174.1 |
| C / uniform | 47.2 | 40.9 | 124–127 | 792–806 | 0.442–0.450 | 3.331–3.401 | 173.5–173.5 |
| C / zipf | 70.3 | 21.3 | 86–89 | 508–518 | 0.033–0.042 | 2.874–3.079 | 171.2–172.3 |
| D / uniform | 47.3 | 40.7 | 125–126 | 2543–2561 | 0.407–0.463 | 4.587–4.706 | 172.2–173.6 |
| D / zipf | 70.2 | 21.3 | 87–89 | 1739–1829 | 0.034–0.037 | 4.266–4.515 | 172.5–172.9 |
| E / uniform | 44.9 | 41.1 | 145–149 | 6683–6820 | 0.549–0.669 | 4.775–5.261 | 171.9–173.8 |
| E / zipf | 68.9 | 21.7 | 94–96 | 4169–4198 | 0.037–0.039 | 5.600–5.828 | 173.7–173.8 |

Fault performance: ranges across uniform and Zipf runs (one observation each). Every individual P50/P95/P99, hit numerator, SELECT and Redis count is in the CSV.

| Group / fault | L1 % | L2 % | SELECTs | Redis commands | P50 ms | P99 ms |
| --- | ---: | ---: | --- | --- | --- | --- |
| A / backfill | 0.0 | 0.0 | 2434–2447 | 1–7 | 1.025–1.160 | 2.491–2.653 |
| A / lost-invalidation | 0.0 | 0.0 | 2097–2097 | 0–6 | 1.006–1.040 | 2.148–2.329 |
| A / avalanche | 0.0 | 0.0 | 2099–2105 | 1–1 | 1.038–1.069 | 2.197–2.347 |
| A / redis-paused | 0.0 | 0.0 | 2088–2094 | 6–6 | 1.021–1.035 | 2.227–2.436 |
| B / backfill | 0.0 | 83.1 | 364–460 | 3078–3177 | 1.027–1.142 | 3.612–3.714 |
| B / lost-invalidation | 0.0 | 87.3 | 223–309 | 2554–2645 | 0.936–1.016 | 3.157–3.382 |
| B / avalanche | 0.0 | 85.6 | 270–333 | 2589–2666 | 0.924–0.992 | 3.088–3.380 |
| B / redis-paused | 0.0 | 83.8 | 258–325 | 2224–2305 | 0.912–0.976 | 365.484–365.685 |
| C / backfill | 51.1 | 32.3 | 357–448 | 1513–2237 | 0.043–0.708 | 3.191–3.332 |
| C / lost-invalidation | 55.3 | 32.5 | 225–284 | 1126–1713 | 0.040–0.561 | 3.138–3.189 |
| C / avalanche | 53.9 | 31.6 | 273–333 | 1206–1789 | 0.041–0.582 | 3.263–3.300 |
| C / redis-paused | 54.1 | 30.9 | 238–308 | 1024–1527 | 0.042–0.563 | 347.485–350.624 |
| D / backfill | 44.9 | 34.7 | 198–432 | 3614–8135 | 0.043–0.738 | 4.799–108.049 |
| D / lost-invalidation | 55.2 | 32.4 | 220–290 | 4239–5783 | 0.041–0.556 | 4.357–4.507 |
| D / avalanche | 53.9 | 31.7 | 266–329 | 4966–6393 | 0.044–0.581 | 4.594–4.624 |
| D / redis-paused | 53.8 | 30.9 | 236–305 | 3909–5246 | 0.046–0.554 | 361.258–387.281 |
| E / backfill | 47.5 | 32.6 | 393–463 | 14122–19551 | 0.045–0.801 | 5.892–110.106 |
| E / lost-invalidation | 53.7 | 33.1 | 235–313 | 9902–14348 | 0.035–0.685 | 5.197–6.068 |
| E / avalanche | 52.8 | 32.1 | 275–351 | 10855–15192 | 0.038–0.669 | 4.963–6.063 |
| E / redis-paused | 52.5 | 30.6 | 252–339 | 9033–13267 | 0.038–0.609 | 342.926–346.105 |

Correctness: maximum windows across both distributions; regression/error counts are totals. “Post-start” means start at/after the first missing commit millisecond; equal-millisecond starts are ambiguous. The controlled held read is known by its latch to start before commit, even when timestamps tie.

| Group / fault | stale reads % | max all / post-start ms | regressions >7 s all / post-start | errors |
| --- | ---: | --- | --- | ---: |
| A / backfill | 0.10 | 8022 / 8022 | 2 / 1 | 0 |
| A / lost-invalidation | 0.02 | 1 / 1 | 0 / 0 | 0 |
| A / avalanche | 0.02 | 1 / 0 | 0 / 0 | 0 |
| A / redis-paused | 0.05 | 2 / 2 | 0 / 0 | 0 |
| B / backfill | 5.06 | 13004 / 13004 | 247 / 246 | 0 |
| B / lost-invalidation | 0.10 | 3 / 3 | 0 / 0 | 0 |
| B / avalanche | 0.02 | 1 / 1 | 0 / 0 | 0 |
| B / redis-paused | 0.33 | 2663 / 2663 | 0 / 0 | 0 |
| C / backfill | 5.46 | 13522 / 13522 | 266 / 264 | 0 |
| C / lost-invalidation | 1.50 | 926 / 926 | 0 / 0 | 0 |
| C / avalanche | 0.07 | 3 / 3 | 0 / 0 | 0 |
| C / redis-paused | 0.91 | 2841 / 2841 | 0 / 0 | 0 |
| D / backfill | 8.71 | 13338 / 13338 | 188 / 187 | 0 |
| D / lost-invalidation | 1.36 | 823 / 823 | 0 / 0 | 0 |
| D / avalanche | 0.05 | 3 / 3 | 0 / 0 | 0 |
| D / redis-paused | 0.66 | 2765 / 2765 | 0 / 0 | 0 |
| E / backfill | 0.06 | 8016 / 1 | 2 / 0 | 0 |
| E / lost-invalidation | 1.39 | 848 / 848 | 0 / 0 | 0 |
| E / avalanche | 0.00 | 0 / 0 | 0 / 0 | 0 |
| E / redis-paused | 0.69 | 2908 / 2908 | 0 / 0 | 0 |
<!-- END RESULTS -->

## Conclusions and limits

- E recorded **zero post-start regressions beyond 7 s** in this run. Its largest
  post-start stale window was **2,908 ms** during Redis pause; loss of one subscriber
  reached **848 ms**, and the cold-start case **0 ms**. These are sampled maxima,
  not proofs of a universal bound. Millisecond timing and one diagnostic clock
  probe (offset bracket -9 to +75 ms including Docker-exec overhead,
  [clock.txt](results/t3-cache/clock.txt)) limit small-window interpretation.
- The literal response-completion criterion is **not satisfied**: E had **two**
  beyond-bound regressions, one held pre-commit request per distribution, up to
  **8,016 ms** old at completion. A also exposes the old-snapshot exception. Its one “post-start” count is the
  held request whose start ties the commit millisecond (verified in the raw
  trace); the injection latch establishes that this read actually started first.
  This matches ADR-010's explicit in-flight-read exception, but does not establish
  the requested stronger literal completion-order wording. A future acceptance rule
  must distinguish admitted post-commit reads from overlapping older operations,
  or require an end-to-end response deadline. No production behaviour was tuned.
- Unversioned B–D allow retained old data to reach new requests beyond 7 s after
  the delayed fill. E's old request still returns, but its rejected fill and L1
  identity fence prevent that retained-data tail. The two E backfill rows have
  **2 literal / 0 post-start** beyond-bound regressions.
- E baseline combined L1/L2 request hit fractions were **85.9% uniform** and
  **90.6% Zipf**. The PRD's 95% hotspot reference was **not reached**. D's combined
  fractions are slightly higher here; short TTLs, write invalidation (the written keys are
  Zipf ranks 2–17, 47.9% of Zipf reads, each rewritten about every 1.6 s) and E's
  stricter admission matter. This experiment does not isolate each cause.
- C reduced Redis traffic relative to B. D's mutex and E's protocol cost more
  Redis commands and do not improve capped throughput. E baseline Zipf P99 was
  **5.600–5.828 ms**, versus A's **2.331–2.444 ms**; low median latency is not a
  tail-latency win. Redis pause raises E P99 to **342.926–346.105 ms**. Rates are
  closed-loop and capped; no maximum sustainable throughput/SLO is established.
- All **20 real PATCH/archive guard probes** rejected RESERVED rows despite the
  earlier AVAILABLE view, on both instances in all five groups. No experiment
  request/write error was recorded. This supports the tested Listing guards;
  the existing Trade DB authority remains outside this experiment's scope.
- Only baseline cases have two repetitions. Faults run once per distribution,
  at one modest catalogue size, with a fixed case order and a shared JVM/host.
  No per-instance heap isolation, large-catalogue capacity/eviction, multi-host
  clocks, process crash, network partition, HTTP or open-loop load was tested.
  Fault-window recovery is evidenced by the sampled stale tails, not a separately
  instrumented time-to-first-good or complete-catalogue reconciliation SLO.


The formal profile completed with **87 tests** (86 upstream/common + Listing
regressions and one long experiment IT), zero failures/errors/skips. Its wrapper
recorded **669 wall seconds**. The ordinary non-profile Listing/common verify
also passed **86 tests** in **17.001 s**; its [output](results/t3-cache/regression.txt)
shows the long experiment stays opt-in. [audit.txt](results/t3-cache/audit.txt)
checks all 104,259 raw read records against run counts/hits/nearest-rank percentiles.

## Supplementary comparisons

[hot-rebuild.csv](results/t3-cache/hot-rebuild.csv) uses twenty simultaneous readers
across both instances. D's actual cold rebuild is compared with a test-only logical
expiry model that serves an old value until its 5 s hard TTL while one asynchronous
rebuild runs. Both add an explicit 50 ms post-query rebuild delay. That artificial
cost is part of the method, not measured production DB latency. Shorter foreground
latency in the logical model buys stale responses; it does not justify changing
the retained AVAILABLE-view policy. Formal values: mutex P50/P99
61.123/62.218 ms, 0/20 stale; logical model 2.707/3.346 ms, 20/20 stale. Both
performed one SELECT. Observed readiness was 62.635/111.711 ms respectively;
the logical value includes a 100 ms Awaitility polling interval, so it is an
observation upper bound, not a precise comparison of rebuild completion times.

[negative-placement.csv](results/t3-cache/negative-placement.csv) isolates placement:
200 repeated or random absent IDs, alternating two node-local 250 ms Caffeine
negative caches versus one 250 ms Redis negative cache. It uses real PG absence
queries and Redis, but omits the E token/mutex protocol to isolate placement.
Its Redis command count is explicit GET/SET calls, unlike the server-wide counter
in the main matrix. This is the L2-negative comparison deferred by ADR-010;
results do not claim to measure total E random-ID memory, which also includes
short-lived Redis load fences. In the formal supplementary run, repeated misses
required 2 SELECTs with L1 versus 1 with L2 (201 GET/SET commands). Random misses
required 200 SELECTs in both; L2 added 400 commands and retained 200 keys at the
end, versus no Redis negative keys for L1. This is not an OOM/capacity test.

## Reproduce and raw evidence

Select JDK21 and start Docker Desktop. No fixed host ports or external credentials
are required. The opt-in profile runs upstream/common and Listing regressions
plus this long IT; the default build does not execute the experiment.

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
scripts/t3-cache.sh
python3 scripts/t3-cache-report.py
# Short diagnostic run (overwrites result files; not the committed formal matrix):
scripts/t3-cache.sh -Dt3.groups=E -Dt3.faults=baseline -Dt3.seconds=3 -Dt3.repeats=1
```

The script overwrites outputs. [run.txt](results/t3-cache/run.txt) records exact
command/start/end/exit code; [output.txt](results/t3-cache/output.txt) keeps portable
measurement/build lines. [measurements.csv](results/t3-cache/measurements.csv) is
one row per matrix case. Gzipped [reads](results/t3-cache/reads.csv.gz) and
[writes](results/t3-cache/writes.csv.gz) preserve every response and PG commit;
[key-writes.csv](results/t3-cache/key-writes.csv) records the guard probes.
