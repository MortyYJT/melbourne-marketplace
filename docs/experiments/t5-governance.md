# T5: traffic governance and performance diagnosis

## Scope and environment

Local functional experiments at laptop scale, not a production capacity claim. Nothing
ran against the shared server. Production code is the merged M5-02 governance (2226807)
except the one case-study change in [§5](#5-diagnosis-case-listing-db-pool-waits-during-a-table-lock),
which was committed on its own, re-measured, and **reverted** because it did not
improve user-visible outcomes.

Each repetition starts **two independent Listing JVMs, one Trade JVM and one Gateway
JVM** as separate processes from the packaged jars. Each uses the server-lite JVM
flags (`-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m -Xss512k`, code cache
48m, direct 32m/64m) plus `-XX:ActiveProcessorCount=2`. Services also use the
server-lite Hikari pool of 5 and the production timeouts. Tomcat is capped at 50
platform threads per instance, the same as production (`SERVER_TOMCAT_THREADS_MAX=50`
for listing, trade and user in `deploy/compose.server-lite.yaml`). PostgreSQL 17 (384 MiB,
`shared_buffers=64MB`), cache Redis 7.4 (16 MiB, `maxmemory 8mb allkeys-lru`) and
auth Redis 7.4 (32 MiB, `noeviction`) run in Docker. **No `--cpus` limit is used and
the JVMs are host processes, so there is no CFS throttling to report.** The
host is an Apple M5 (10 cores, 24 GiB) running macOS 26.7.3; the Docker Desktop VM
has 10 CPUs and 7.75 GiB, shared with dev1's T4 Elasticsearch work. Exact versions
and timestamps are in each suite's `environment.txt`.

The load generator is **co-located**: one parent JVM (`-Xmx512m`,
`ActiveProcessorCount=4`) sends each scheduled operation on its own virtual thread.
Test-only relays sit between processes: a round-robin HTTP relay in front of the two
Listing JVMs, an HTTP relay in front of Trade that injects authority delay and counts
concurrent `/internal` calls, and two TCP relays to the same cache Redis. Pausing one
of those TCP relays hangs either the gateway limiter or the Listing cache, not both.
Users are 64 synthetic RS256 identities served by a JWKS fixture, so the gateway and
services run real JWT validation and denylist reads. No User JVM runs. **RocketMQ is
off**: synchronous publication and the Trade DB/outbox are audited, but asynchronous
Listing projection convergence is not covered.

Timing and data provenance (times UTC+8; each suite's `environment.txt` holds UTC):

| Suite | Ran | Status |
| --- | --- | --- |
| algorithms | 09:11–09:16 | kept |
| matrix, first attempt | 09:16–09:47 | **discarded**: overlapped dev1's T4 formal run (09:22–09:35); CPU sampling broken (macOS `ProcessHandle` gives no CPU time for child processes); JFR path broken by a space in the repo path |
| threads | 09:49–10:06 | kept; no other load reported in this window |
| matrix, second attempt | 10:31–11:13 | **discarded**: JFR (`settings=profile`, started on listing-a for the pool fault) caused `OutOfMemoryError: Metaspace` under the 96 MiB cap in 2 of 3 governed environments (17 × HTTP 500 in two pool runs, one audit replay failed). See §6 |
| matrix (reported) | 11:15–11:47 | kept; JFR off, Metaspace sampled; no OOM; no other load (dev1 idle, reviewer code-only) |
| case-after (Listing pool wait 1 s, commit 667963e) | 11:58–12:07 | kept; after the lead's 262c500 server ship; see §5 |
| case-after-3s (pool wait 3 s, uncommitted) | 12:07–12:16 | kept; see §5 |

The JFR recordings and thread dumps of the uncontaminated second-attempt runs (rep 1
on/off, reps 2–3 off) are used only as diagnosis evidence in §5, not as metrics.

Harness provenance: all reported suites ran from the uncommitted harness. For the
reported matrix its Java sources are those committed in 6c417e2. Later commits changed
only the Python analysis scripts and the `repeats_requested` label. The earlier
algorithms and threads suites ran the same workload code (`T5Comparisons`, `T5Workload`,
`T5Environment`) but an older sampler: no Metaspace column, JFR not yet opt-in, and
different report details. The
case-after suites ran on committed code (667963e, plus a local 3 s value for
case-after-3s), but their `environment.txt` template lines say otherwise; correction
lines were appended. Future runs should record a hash of any harness diff.

## 1. Method (§7.3)

- **Open loop.** Every operation has a precomputed arrival time (seed 503) and is
  dispatched at that time whether or not earlier ones finished. Latency runs from the
  *scheduled arrival* to the response, so generator stalls cannot hide queueing.
  Offered rate (arrivals) and effective throughput (correct completions) are reported
  separately.
- **Mixed load, 40 logical ops/s:** 30% browse (first page, 10 items), 40% detail
  (Zipf s=1.1 over 63 listings), 10% offer, 10% trade (offer → accept → simulated
  payment → cancel with refund; four HTTP calls), 10% owner publish (Listing → Trade
  authority). The catalogue has 5,000 AVAILABLE listings plus a fresh owner listing
  per write operation.
- **Outcome classes.** *Correct* = 2xx and the body passed semantic checks (IDs,
  status, amounts). *Rejected* = 429 (limiter/hot key). *System error* = transport
  failure or 5xx, including breaker/bulkhead 503 and gateway budget 503. *Incorrect* =
  anything else (none occurred). Throughput counts only correct operations. A 429 is
  never counted as success.
- **Windows.** 6 s warm-up, then 24 s measured: 4 s pre-fault, 8 s fault, 12 s
  recovery. Trade-down measures 30 s; its restart begins at 12 s and the fault ends
  when Trade reports healthy. Recovery time = from fault end until the last 1 s bucket
  where non-targeted success fell below 95% of its pre-fault value.
- **Repetitions.** 3 per cell; governance order alternates per repetition. Tables show
  mean ± sample standard deviation over the three.
- **Correctness audit** after every run. Failed publications are replayed by the owner
  with the same Idempotency-Key (after the breaker's open window when governance is
  on), and every still-active trade is cancelled. The audit then checks: ≤1 active
  trade per listing; the authority row matches its trade; trade/offer amounts match;
  exactly one payment/refund per trade with matching amounts; every cancelled paid
  trade has a refund; no duplicate outbox events; the outbox count per trade is
  correct; no IN_PROGRESS/UNCERTAIN idempotency rows; and every successful publish is
  AVAILABLE at version 1. **Every run in every reported suite finished with 0 violations.**
- **Small-sample percentiles.** Percentiles use nearest rank. Per class and fault phase a
  run has only 32–128 operations, so a "P99" there is the maximum (n < 100) or the
  second-largest value; such columns are labelled "P99/max". Whole-run P99 uses
  960–2,016 operations.
- **Process metrics** are sampled once per second from each JVM's `/actuator/prometheus`:
  CPU time, GC pauses, heap, live platform threads, Hikari active/pending/timeouts,
  Tomcat busy threads and (matrix and case suites) Metaspace used.

What `GOVERNANCE_ENABLED` toggles: gateway Redis token buckets and Sentinel category
caps, the Listing-detail and offer hot-key limits, and the Listing→Trade bulkhead and
breaker. **Timeouts are always on** in both arms (gateway 3.5 s per route and 10 s
outer budget, Listing→Trade 1.5 s read, cache Redis 300 ms). So "governance off" still
means bounded waits, not the unbounded worst case.

## 2. Fault matrix: governance on vs off

Raw: [matrix/](results/t5-governance/matrix/): `requests.csv.gz` (one row per logical
operation), `metrics.csv` (1 s process samples), `runs.csv`, `audits.csv`, `EXPLAIN
(ANALYZE, BUFFERS)` of the browse queries per run, `pg_stat_activity` waits during the
pool fault, and the generated [summary.md](results/t5-governance/matrix/summary.md),
which includes every class/phase and P50/P90/P95/P99. 48 runs: 8 faults × on/off ×
3 repetitions. Every audit had 0 violations.

### 2.1 Whole measured window

Correct/s is computed over the wall window, which includes the drain. "Sys" is the
count of transport/5xx operations per run, and recovery is defined in §1.

| Fault (injected 4–12 s) | Gov | Offered | Correct/s | Non-hot success | 429 share | Sys errors | P99 ms | Recovery ms |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| baseline | off | 960 | 40.0 | 100% | 0 | 0 | 66 ± 8 | – |
| baseline | on | 960 | 40.0 | 100% | 0 | 0 | 67 ± 2 | – |
| hot listing (+120 detail/s, +12 offers/s on one ID) | off | 2016 | 84.0 | 100% | 0 | 0 | 49 ± 2 | 0 |
| | on | 2016 | 68.3 | 100% | 18.7% | 0 | 52 ± 3 | 0 |
| slow Trade (1.2 s, +20 publishes/s) | off | 1120 | 46.7 | 100% | 0 | 0 | 1,230 | 0 |
| | on | 1120 | 39.3 ± 0.6 | 95.8 ± 1.5% | 0 | 177 ± 13 | 1,220 | 3,670 ± 3,200 |
| Trade timeout (2 s > 1.5 s read, +20 publishes/s) | off | 1120 | 38.7 | 96.7% | 0 | 192 | 1,520 | 0 |
| | on | 1120 | 38.0 ± 0.3 | 94.9 ± 0.8% | 0 | 209 ± 8 | 1,520 | 4,000 ± 1,700 |
| Trade down (stopped at 4 s, restart at 12 s; 30 s window) | off | 1200 | 35.5 | 88.7% | 0 | 136 ± 2 | 68 ± 2 | 0 |
| | on | 1200 | 35.1 ± 0.3 | 87.7 ± 0.8% | 0 | 147 ± 10 | 64 | 3,000 ± 2,600 |
| pool saturation (ACCESS EXCLUSIVE lock on `listings`) | off | 960 | 34.8 ± 0.2 | 87.0 ± 0.6% | 0 | 124 ± 6 | 3,510 | 0 |
| | on | 960 | 34.6 ± 0.2 | 86.4 ± 0.4% | 0 | 130 ± 4 | 3,510 | 0 |
| limiter Redis hung (TCP paused) | off | 960 | 40.0 | 100% | 0 | 0 | 53 | 0 |
| | on | 960 | 40.0 | 100% | 0 | 0 | **830 ± 19** | 0 |
| listing-cache Redis hung (TCP paused) | off | 960 | 40.0 | 100% | 0 | 0 | 402 ± 19 | 0 |
| | on | 960 | 40.0 | 100% | 0 | 0 | 410 ± 3 | 0 |

### 2.2 During the fault, per request class

Fault-phase figures (8 s; Trade down ≈ 11.7 s until health returns). Class sizes per
run are in parentheses; with n ≤ 128 the last column is the largest or second-largest
latency, not a stable P99. The full P50/P90/P95/P99 per class and phase are in `summary.md`.

| Fault | Gov | Class | Success | 429 | Sys | P50 ms | P99/max ms (n per run) |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| hot | off | hot detail (959) | 100% | 0 | 0 | 5 | 16 |
| hot | on | hot detail (959) | 66.6% | 320 | 0 | 6 | 25 |
| hot | off | hot offer (95) | 100% | 0 | 0 | 10 | 35 |
| hot | on | hot offer (95) | 41% | 56 | 0 | 7 | 39 |
| hot | off / on | non-hot detail | 100% / 100% | 0 | 0 | 6 / 7 | 16 / 27 |
| slow Trade | off | publish + storm (191) | 100% | 0 | 0 | 1,220 | 1,230 |
| slow Trade | on | publish (32) | 18.8% | 0 | 26 | 11 | 1,230 |
| slow Trade | on | storm publish (159) | 14% | 0 | 137 | 13 | 1,230 |
| slow Trade | off / on | browse, detail, offer, trade | 100% / 100% | 0 | 0 | ≤ 40 | ≤ 64 |
| Trade timeout | off | publish + storm (191) | 0% | 0 | 191 | 1,510 | 1,520 |
| Trade timeout | on | publish + storm (191) | 0% | 0 | 191 | 12–13 | 1,520 |
| Trade down | off / on | offer, trade, publish | 0–2.2% (on-arm publish 0.0%, offer 0.7%) | 0 | ≈ 45 each | 6–15 | 20–253 |
| Trade down | off / on | browse, detail | 100% | 0 | 0 | 8–12 | 16–20 |
| pool | off | browse (96) | 42% | 0 | 56 | 3,510 | 3,520 |
| pool | off | detail (128) | 60.7% | 0 | 50 (7 × 500) | 2,270 | 3,510 |
| pool | off | publish (32) | 43.8% | 0 | 18 | 3,500 | 3,510 |
| pool | on | browse / detail / publish | 41.7% / 56.5% / 41.7% | 0 | 56 / 56 (10 × 500) / 19 | ≈ same | ≈ same |
| pool | off / on | offer, trade (Trade DB) | 100% | 0 | 0 | 14–48 | 19–84 |
| limiter hung | on | browse, detail, offer, publish | 100% | 0 | 0 | 175–191 | 218–229 |
| limiter hung | on | trade (4 gateway calls) | 100% | 0 | 0 | 795 | 888 |
| cache hung | off / on | detail, publish | 100% | 0 | 0 | 347–367 | 400–418 |

Recovery-phase publish success, governance on: slow Trade 69%, Trade timeout 65%,
Trade down 79% (off: 100% in all three). The breaker stays open for its 5 s window
after the dependency is healthy again.

### 2.3 Process metrics (per run, mean of 3)

From `summary.md` (CPU s and GC are deltas over the measured window; maxima are over
1 s samples):

| Cell | Gateway CPU s | Listing-a CPU s | Listing Tomcat busy max | Hikari pending max (per Listing) | Listing live threads max | Metaspace max MiB (Listing) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| baseline off | 5.74 ± 0.30 | 3.12 ± 0.18 | 2 | 0 | 65–67 | 87.6–88.2 |
| baseline on | 6.21 ± 0.13 | 3.17 ± 0.13 | 2 | 0 | 70–74 | 88.7–89.2 |
| hot off | 6.02 ± 0.39 | 4.19 ± 0.24 | 2 | 0 | 71–72 | 89.3 |
| hot on | 7.11 ± 0.12 | 4.52 ± 0.23 | 2 | 0 | 79–82 | 90.6–90.7 |
| slow Trade off | – | 2.52 ± 0.29 | 18–19 | 0 | 85–87 | 89.8–89.9 |
| slow Trade on | – | 2.42 ± 0.19 | 9 | 0 | 84–85 | 91.1 |
| pool off | 2.77 ± 0.14 | 2.19 ± 0.36 | **48–50** | **34–36** | 120 | 91.4–91.9 |
| pool on | 3.59 ± 0.07 | 1.97 ± 0.00 | **49–50** | **33–35** | 126 | 93.3 |
| limiter hung on | 3.42 ± 0.14 | – | – | – | – | – |

GC: 4–14 young collections per 24 s window per JVM, ≤ 0.16 s total pause. Heap
max 69–90 MiB of 160 MiB. GC was not a factor in any fault.

### 2.4 Findings

- **Baseline cost of governance:** no measurable latency difference (P99 66 vs 67 ms,
  P50 within 1 ms). Gateway CPU rose 8% (5.74 → 6.21 s per window) for a Redis Lua
  call plus Sentinel entry per request. The gateway live thread count rose by about 5
  (the extra Lettuce/Sentinel threads).
- **Hot listing:** with governance on, the per-instance hot-key rule capped the hot ID
  at ≈ 80 detail reads/s (2 instances × 40) and ≈ 5 offers/s (one Trade × 5). That
  rejected 33% of hot reads and 59% of hot offers with 429. It **bought nothing
  measurable for non-hot traffic**: with governance off, all 120 hot reads/s were
  Caffeine L1 hits at P50 5 ms, and non-hot success was 100% in both arms. The rule
  is insurance against a hot ID whose cache is cold or invalidated in a loop. That
  case was not injected. Rejections are separated from errors, so effective throughput
  falls from 84 to 68 correct/s by design.
- **Slow Trade (1.2 s, still succeeding):** governance made publishing **worse**. The
  slow-call breaker (≥ 50% of calls > 1 s) opened and the bulkhead capped concurrent
  authority calls at 16 (2 × 8; the relay measured 16 vs 30 off). Most publishes then
  failed fast with 503 (P50 11–13 ms) instead of succeeding in 1.2 s. Reads, offers
  and trades were unaffected in both arms. Listing Tomcat peaked at 18–19 busy threads
  of 50 without governance, so nothing shared was close to exhaustion. At this load
  the breaker traded availability for protection that was not needed. The cost
  continued 5 s into recovery (69% publish success). All failed publications
  succeeded on owner retry with the same key.
- **Trade timeout (2 s > 1.5 s read timeout):** both arms failed every publish (the
  dependency was effectively down). Governance converted 1.5 s failures into 12 ms
  failures (P50) and halved the in-flight authority calls seen by Trade (relay peak
  22–25 vs 49; the relay counts calls Listing already abandoned). The cost was 17
  extra failures in the 5 s after recovery.
- **Trade down:** failures were fast in both arms (< 20 ms P50), so the breaker had
  nothing to speed up. Note that in the harness the test relay in front of Trade caught
  the refused connection and answered 503 itself (`T5Proxies` catches `IOException`):
  Listing and the gateway saw a fast 5xx from the relay, never a refused connection.
  Without the relay, Listing's 500 ms connect timeout and the gateway's IOException→503
  mapping should also fail fast, but that exact path was not exercised here. Reads stayed at 100%. Recovery
  took 3.0 ± 2.6 s with governance versus 0 without (breaker open window; the spread
  depends on where in the 5 s window Trade came back).
- **Pool saturation:** M5-02 governance has no control on this path; both arms were
  identical. Browse and publish waited for a Listing DB connection until the gateway's
  3.5 s budget expired (503). Cache-miss detail reads mostly did too, but 52 of them
  (22 off, 30 on, over 3 runs each) failed earlier, after 0.48–3.36 s, as Listing
  HTTP 500: `ListingMapper.find`'s existing 2 s statement timeout raised
  `QueryTimeoutException`, which the common handler maps to 500 (§6). Tomcat reached 48–50/50 busy and Hikari
  had 33–36 waiters per instance. Trade-side work (offers, trades) was unaffected
  because it uses a separate database pool. See §5.
- **Limiter Redis hung:** admission failed open as designed (0 errors, 0 false 429s),
  but every gateway request first waited for the 150 ms command timeout or 200 ms
  deadline. Single-call P50 rose to ~180–190 ms; a 4-call trade flow reached
  795 ms P50 / 888 ms max (32 flows per run). Heap stayed bounded (gateway per-run heap maxima 78.2, 79.6 and 86.5 MiB; mean
  81.5), which confirms
  the M5-02 queue bound in an end-to-end run. A cheaper design would trip a local
  circuit for the limiter after N timeouts; that is a possible follow-up, not changed
  here.
- **Listing-cache Redis hung:** both arms identical. Detail and publish (which use
  Redis for the cache and the rebuild mutex) paid ~350 ms per request (300 ms Redisson
  timeout) and fell back to SQL; nothing failed.
- **Correctness:** across all 48 runs there were 0 audit violations, 0 duplicate
  payments/refunds, and no lost or invented publications. Governance changed which
  requests got to try, never the outcome of a request that ran.
- **Effective throughput vs P99:** no cell achieved a lower P99 by rejecting work.
  The only 429s were hot-key rejections, and the governed hot cell's P99 (52 ms) was
  not lower than off (49 ms).

## 3. Rate-limit algorithms

Standalone harness ([T5Comparisons](../../marketplace-trade/src/test/java/com/melbournemarketplace/trade/t5/T5Comparisons.java))
against a fresh Redis 7.4 container (same 16 MiB/8 MiB settings), one blocking RESP
connection, `EVALSHA`, open-loop schedule. Limit: 50 per 1 s; the token bucket is
the **production** `token-bucket.lua` with rate 50/s and capacity 50. Schedules are
aligned to Redis server-time seconds so fixed windows start at the boundaries.
Patterns: `steady-2x` = 100/s for 10 s; `boundary-burst` = 50 requests in the last
50 ms of a window plus 50 in the first 50 ms of the next, five times;
`on-off` = 200/s for 0.5 s then 1.5 s idle, five cycles.
Raw: [algorithms.csv.gz](results/t5-governance/algorithms/algorithms.csv.gz),
summary: [summary.md](results/t5-governance/algorithms/summary.md).

| Pattern | Algorithm | Admitted / offered | Max admitted in any 1 s | Key size (bytes) |
| --- | --- | ---: | ---: | ---: |
| steady-2x | fixed window | 500 / 1000 | 51 | 88 |
| steady-2x | sliding log | 500 / 1000 | 50.7 ± 0.6 | 840 |
| steady-2x | token bucket | 549 / 1000 | 99 | 136 |
| boundary-burst | fixed window | 499 ± 1.7 / 500 | **100** | 88 |
| boundary-burst | sliding log | 250 / 500 | 50 | 848 |
| boundary-burst | token bucket | 270 / 500 | 54 | 144 |
| on-off | fixed window | 250 / 500 | 50 | 80 |
| on-off | sliding log | 250 / 500 | 50 | 840 |
| on-off | token bucket | 370 / 500 | 74 | 136 |

(± omitted where all three repetitions were identical.) Readings:

- Fixed window admitted **2× the limit within 100 ms** at a window edge (100 in 1 s).
- Sliding log never exceeded 50 in any 1 s interval. It stores one sorted-set member
  per admitted request: 840–848 bytes per key at limit 50, about 6–10× the others,
  and the cost grows linearly with the limit.
- The token bucket admitted its capacity *on top of* the rate after idle time: 99 in
  the first second of `steady-2x` (50 burst + 50 refill) and 74 per burst in `on-off`.
  That burst allowance is intentional (ADR-012 sets capacity = 2× rate for users),
  but it is not a strict "≤ N per second" guarantee.
- Per-decision latency (P50 330–540 µs, P99 ≈ 1–1.6 ms) is dominated by the Docker
  Desktop port-mapping round trip and is statistically indistinguishable between
  algorithms here. Server-side script cost was not isolated.
- Worst generator lateness was 4.5–8 ms against the schedule, small relative to the
  50 ms bursts.

## 4. Platform threads vs virtual threads (IO-bound)

Workload: owner publish only. The path is Listing Tomcat thread → idempotency claim
transaction → HTTP to Trade (relay adds **400 ms**, below the 1.5 s read timeout) →
finish transaction. No transaction spans the HTTP call. Two Listing instances,
governance **off** (so the bulkhead does not cap authority calls), Hikari 5 per
instance. The platform arm sets `server.tomcat.threads.max=20` per instance, which
deliberately makes the thread ceiling reachable at laptop load. The virtual arm sets
`spring.threads.virtual.enabled=true`. Open-loop 40/80/160 publishes/s, 5 s warm-up +
15 s measured, 3 repetitions each. Raw and summary: [threads/](results/t5-governance/threads/).

| Arm @ offered/s | Correct / offered | P50 ms | P99 ms | Peak concurrent Trade calls | listing-a live platform threads max |
| --- | ---: | ---: | ---: | ---: | ---: |
| platform-20 @ 40 | 600 / 600 | 422 | 446 ± 26 | 17–19 | 76 ± 11 |
| virtual @ 40 | 600 / 600 | 423 | 449 ± 21 | 18–19 | 62 ± 10 |
| platform-20 @ 80 | 1200 / 1200 | 415 | 437 ± 27 | 34–40 | 79 ± 6 |
| virtual @ 80 | 1200 / 1200 | 415 | 440 ± 25 | 36–37 | 65 ± 7 |
| platform-20 @ 160 | **766 ± 8 / 2400** | 3,500 | 3,550 | **40** (= 2 × 20) | 84 ± 4 |
| virtual @ 160 | **2400 / 2400** | 415 | 480 ± 78 | **70–84** | 70 ± 2 |

- Below the thread ceiling (40, 80/s) the two arms are indistinguishable: latency is
  the injected 400 ms plus ~15–20 ms.
- At 160/s the platform arm needs ~64 concurrent requests for 2 × 20 threads. Its
  theoretical ceiling is ≈ 2 × 20 / 0.415 s ≈ 96/s, yet only **32% (766/2400)**
  completed correctly. Requests queued in Tomcat until the gateway's 3.5 s route
  timeout returned 503 (P50 = 3.5 s). Listing kept executing the requests the gateway
  had already abandoned, so goodput fell below capacity. Effective throughput by
  arrival window was ≈ 51/s. This is overload collapse without admission control, not
  a thread-model property alone. All 1,630 failed publications later succeeded on an
  owner retry with the same key, with 0 audit violations.
- With virtual threads the same load completed fully, but **peak concurrent Trade
  calls rose to 70–84**: the concurrency the thread pool used to bound moved
  downstream. With governance on, the authority bulkhead (8 per instance) would cap it
  at 16 again; Trade and its pool are the real limits. Hikari pending stayed 0 here
  only because no transaction spans the 400 ms wait. A path that held a connection
  across the IO would be capped by the 5-connection pool regardless of thread type.
- In the platform @ 160 cell, Listing's own Prometheus scrape usually could not get one
  of the 20 busy threads, so its CPU/GC figures in `summary.md` are incomplete (they
  look implausibly low); they are not used above.
- Virtual threads do not show in `jvm_threads_live_threads` (platform threads only),
  and Tomcat reports busy = -1 under virtual threads. Carrier pinning was not measured
  (no `jdk.VirtualThreadPinned` analysis).
- The gateway is reactive (Netty event loop) in both arms and was not part of this
  comparison.

## 5. Diagnosis case: Listing DB-pool waits during a table lock

Scenario: the matrix `pool` fault. An `ACCESS EXCLUSIVE` lock on `listings` is held
from 4 s to 12 s, the way a careless migration or manual DDL would hold it, under the
normal 40 ops/s mix. Both governance arms behave identically here (§2), so the case
covers both. Evidence lives in [case-evidence/](results/t5-governance/case-evidence/):
thread-dump groupings ([scripts/t5-thread-dump.py](../../scripts/t5-thread-dump.py)),
JFR park summaries ([scripts/t5-jfr-parks.py](../../scripts/t5-jfr-parks.py)), and
per-second timelines (`pool-timeline.csv` in each suite, from `t5-report.py`).

### 5.1 Locate

1. **Symptom (matrix, 3 reps per arm).** During the lock, browse succeeded 42%,
   detail 57–61% and publish 42–44%. Browse and publish failures, and most detail
   failures, were the gateway's 3.5 s route timeout (503). 52 detail failures (22 off,
   30 on) were Listing HTTP 500s after 0.48–3.36 s: `ListingMapper.find` carries a 2 s
   statement timeout (`@Options(timeout = 2)`), and once a miss leader got a connection
   its query timed out on the lock as `QueryTimeoutException`. Browse `page`/`count`
   have no statement timeout, so they held their connections for the whole lock.
   Offers and trades (Trade's own DB) stayed at 100%.
2. **Process metrics.** Listing Tomcat climbed 2 → 16 → 30 → 39 busy threads in the
   first four seconds of the lock and then hit 50/50. Hikari had up to 40 waiters per
   instance. Listing's own 1 s Prometheus scrape failed 6 times per arm (over 3 runs × 2
   instances): monitoring went blind exactly when it was needed.
3. **PostgreSQL** (`*-pool-pg-waits.csv` at 8 s): 10 `listing_db` sessions `active`
   waiting on `Lock/relation`, i.e. both instances' 5 pooled connections, plus the
   lock holder `idle in transaction`.
4. **Thread dumps at 8 s** ([thread-dumps-before.csv](results/t5-governance/case-evidence/thread-dumps-before.csv)),
   50 Tomcat threads on listing-a per dump:
   - 14–28 in `HikariPool.getConnection` ← `ListingMapper.page` ← `ListingService.browse`;
   - 3–5 in a PostgreSQL socket read under `browse` (holding the 5 connections, blocked
     on the lock);
   - 8–12 in `getConnection` ← `ListingMapper.find` ← `ListingDetailCache.load/uncached`
     (cache misses);
   - 3–10 parked in `CompletableFuture.join()` at `ListingDetailCache.get`, i.e.
     single-flight followers waiting, without a timeout, on a miss leader that is
     itself waiting for a connection;
   - up to 14 in `getConnection` under `PublicationService.execute` (publish claims).
5. **JFR** (`settings=profile` on listing-a; recordings from the uncontaminated runs
   of the discarded second attempt, [jfr-tomcat-parks.csv](results/t5-governance/case-evidence/jfr-tomcat-parks.csv)):
   Tomcat threads parked 205–252 s in total per run inside Hikari acquisition, with a
   longest single wait of 7.25–7.45 s, longer than the gateway's 3.5 s budget.
   Single-flight joins added 24–69 s (longest 6.1–7.1 s). CPU samples were negligible:
   this is waiting, not computing.
6. **SQL plans** (`EXPLAIN (ANALYZE, BUFFERS)` per run): first page by newest uses
   `listings_public_newest` (0.016–0.051 ms, 5 buffers); first page by price uses
   `listings_public_price`; the exact total `count(*)` is a sequential scan of ~5,200
   rows (1.07–1.46 ms, 447 buffers). No plan problem at this scale; the count cost is
   the known M2-04 item and was not what failed here.

**Did a cache hit need a DB connection?** (The lead's hypothesis.) No. Listing has no
JPA, so there is no open-in-view; `ListingDetailCache.get` is
`@Transactional(NOT_SUPPORTED)` and acquires no connection; and no hit-path frame
appears under `getConnection` in any dump. Real hits were served during the lock:
72 (off) and 57 (on) detail reads completed in under 200 ms, all arriving within the
first ~4.1 s of the lock. They then stopped for two coinciding reasons: (a) ADR-010's L2 payload
expires 4–5 s after it was loaded and hits do not renew it, so after ~5 s of DB
unavailability every listing is a miss; (b) from ~7 s every Tomcat thread was busy,
so even a would-be hit queued. Detail reads arriving from 8.6 s into the run "succeeded"
only by waiting until the lock cleared at 12 s (all 321 such slow successes completed between 12.06 and 12.31 s).

**Diagnosis:** DB-bound requests (mostly uncached browse) waited for a pooled
connection far longer than any caller would wait (Hikari default `connectionTimeout`
30 s versus the gateway's 3.5 s). Inside the pool, the browse `page` and `count`
queries have no statement timeout and held all 5 connections for the whole lock;
only `find` has one (2 s), and it surfaced as a 500. That exhausted the shared Tomcat pool, blinded
monitoring, and left Listing working on requests the gateway had already failed.

### 5.2 Fix attempt and re-measurement

Hypothesis: bounding pool acquisition below the caller's budget frees threads, keeps
hits and health reachable, and stops abandoned work. Commit 667963e set
`spring.datasource.hikari.connection-timeout: 1000` for Listing. The same scenario was
re-run (`--faults=baseline,pool`, 3 reps per arm, [case-after/](results/t5-governance/case-after/)),
plus an uncommitted 3 s variant ([case-after-3s/](results/t5-governance/case-after-3s/)).
Lock-window totals are summed over 3 repetitions and count arrivals by whole second
4–11 (4.000–11.999 s) for both detail and browse, from `pool-timeline.csv`. §2.2 uses
the fault phase, which starts at injection (≈ 4.006 s), so its counts differ slightly.
Success is the mean ± sd.

| Listing pool wait | Gov | Non-hot success, whole run | Detail OK during lock (fast < 200 ms) | Browse OK during lock | Tomcat busy max | Hikari waiters max | Hikari timeouts per instance per run | Listing-a CPU s |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 30 s (default) | off | 87.0 ± 0.6% | 233 / 384 (72) | 120 / 288 | 50 | 40 | 0 | 2.19 |
| 30 s (default) | on | 86.4 ± 0.4% | 217 / 384 (57) | 120 / 288 | 50 | 40 | 0 | 1.97 |
| 3 s (variant) | off | 85.0 ± 0.4% | 199 / 384 (79) | 102 / 288 | 50 | 38 | 50 | 3.33 |
| 3 s (variant) | on | 85.4 ± 0.2% | 211 / 384 (95) | 100 / 288 | 50 | 38 | 50 | 3.23 |
| 1 s (commit) | off | 78.5 ± 0.1% | 104 / 384 (70) | 33 / 288 | 24 | 16 | ≈ 79 | 3.68 |
| 1 s (commit) | on | 78.9 ± 0.7% | 114 / 384 (84) | 35 / 288 | 24 | 16 | ≈ 78 | 3.76 |

During the fault, with 1 s, failed requests returned in ~1 s instead of 3.5 s
(browse/publish P50 1,010–1,014 ms vs 3,500 ms; detail P50 900–960 ms vs 2,270–2,410 ms).
Baseline runs had 100% success in every suite. Baseline P99 varied 62–96 ms
across suites (95.5 ± 20 ms in one), which is run-to-run noise rather than an effect:
no baseline run had a pool wait. All audits: 0 violations. Every publication that
failed with the pool timeout succeeded on an owner retry with the same key.

### 5.3 Result: honest outcome

- The 1 s bound did what it mechanically promised: Tomcat stayed under half busy,
  Hikari waiters fell from 40 to 16, monitoring stayed reachable, and the live thread
  count dropped from 120 to ~90.
- It **did not improve user outcomes; it made them worse.** Non-hot success fell
  8.5 points, because requests that would have completed inside the gateway's 3.5 s
  budget once the lock cleared now failed after 1 s. Fast cache hits did not rise
  meaningfully (72→70 off, 57→84 on): hits were limited by L2 expiry, not by threads.
  Listing also spent more CPU (3.7 vs 2.2 s per run), mostly logging a full stack
  trace for each of ~79 pool-timeout 500s per instance.
- A 3 s bound (just under the caller budget) was close to the default (85% vs 87%)
  and still saturated Tomcat, so it is not a clear win either.
- **Decision:** the change was reverted (0194feb); the branch's production code equals
  2226807. The bottleneck is real and located, but at this lock length the default is
  the best of the three measured values for users. Tuning pool acquisition alone is
  the wrong lever.

What would address the root cause, unmeasured here and left for a future decision:
keep a DB lock from turning reads into misses (serve the last L2 value for a bounded
period while the DB is unavailable; ADR-010 deliberately does not); give uncached
browse its own concurrency cap, so it cannot occupy every Tomcat thread; set a
`lock_timeout`/`statement_timeout` for browse so lock-blocked queries release their
connections; and bound the single-flight `join()`. Operationally: avoid
`ACCESS EXCLUSIVE` DDL on `listings` under traffic (use `CREATE INDEX CONCURRENTLY`
and similar).

## 6. Other findings and follow-ups

- **Metaspace headroom (fixed by the lead in production).** Locally, under the
  server-lite cap `-XX:MaxMetaspaceSize=96m` (kept for all reported runs), Listing's
  Metaspace reached 87.6–89.2 MiB at baseline and 91.4–93.6 MiB by the end of an env
  (~6 min of traffic); Trade 71.5–73.3, Gateway 64.9–66.4. Starting JFR
  (`settings=profile`) on a governed Listing caused `OutOfMemoryError: Metaspace` in
  2 of 3 environments (second matrix attempt, discarded). The lead read the production
  values: after 4 h, Listing used 90.1 MiB of 96 MiB (classes constant at 18,932, still
  growing ~1 MiB/h), Trade 80, User 72, Gateway 67 MiB. Main commit 262c500 raised
  `MaxMetaspaceSize` to 128m (compose, Dockerfile.runtime, README, JFR.md); it is live
  on the server. The harness was not changed to 128m, so the reported numbers match
  the cap they were measured under.
- **DB unavailability answers 500 with a full stack trace** (named follow-up, unchanged
  in M5-03; fixed in M5-02F, see below). This already happens in production today with the
  30 s pool wait: under a table lock, `ListingMapper.find` fails after its 2 s
  statement timeout as `org.springframework.dao.QueryTimeoutException` (the 52
  matrix 500s). With a shorter pool wait (case-after), acquisition failures arrive
  wrapped: mapper calls as `MyBatisSystemException` → `PersistenceException` →
  `CannotGetJdbcConnectionException` → `SQLTransientConnectionException`, and
  `@Transactional` commands (`PublicationClaims.claim`) as
  `CannotCreateTransactionException` → `SQLTransientConnectionException`. Spring
  matches the top-level type, so all of them land in `CommonExceptionHandler`'s
  `@ExceptionHandler(Exception.class)`: `INTERNAL_ERROR` plus one stack trace per
  request. They should be 503 `UPSTREAM_UNAVAILABLE` with `Retry-After` and one log line.
  **M5-02F:** the common handler now walks the cause chain and maps
  `SQLTransientConnectionException`/`QueryTimeoutException` to that 503, logging one line
  ([re-measure](m5-02f-remeasure.md) §4: the 52 Listing 500s became 0).
- **Limiter Redis hung costs ~200 ms per gateway call.** It fails open correctly, but
  a 4-call flow pays it four times (888 ms max over 32 flows per run).
  **M5-02F:** after a failure the gateway skips limiter Redis for 1 s, then a single
  request re-probes it. The first (pre-CAS) version, which was load-measured, cut
  single-call P50 to 12–19 ms but still sent every request arriving at window expiry to
  Redis (15.3% of single-call operations > 150 ms; whole-run P99 223 ms). The
  single-probe version is test-verified, not load-measured
  ([re-measure](m5-02f-remeasure.md) §3).
- **Slow-call breaker threshold.** At 1.2 s Trade latency with idle Listing threads, the
  breaker cost 81–86% of publishes with no measured benefit.
  **M5-02F:** the slow-call rule was removed; only the error-ratio rule remains (the
  1.5 s read timeout turns a hung Trade into errors). Re-measured: governed publish
  success during the fault 18.8% → 67.7%, recovery 3,670 ± 3,200 ms → 0; the remaining
  failures are bulkhead rejections ([re-measure](m5-02f-remeasure.md) §1).
- **Hot-key caps** cost 33% of hot reads with no measured non-hot benefit while L1
  absorbed them. They remain insurance for cold or invalidation-looping hot IDs, a
  scenario not injected here.


## 7. Not measured / limitations

- One host, co-located generator; host-process JVMs without cgroup memory/CPU limits.
  Server-lite runs each service in a 384 MiB container on 2 vCPU. The absolute
  latencies and the CPU seconds do not transfer. The mechanisms do: production uses
  the same 50 Tomcat threads, Hikari pool of 5 and timeouts, so the §5 Tomcat
  exhaustion and monitoring blackout under a table lock apply to the server.
- Load is modest (40 ops/s baseline). The thread experiment used 20 Tomcat threads to
  reach the ceiling. Higher-load saturation of the gateway or PostgreSQL was not explored.
- MQ off: asynchronous projection, outbox publishing lag and the expiry consumer were
  not exercised. The expiry scan was disabled.
- Hot-key and Sentinel caps are per instance; only two Listing instances and one
  gateway were run. A multi-gateway Redis-bucket race was not tested.
- Search (ES) was not running; its optional-route degradation is covered by M4-03 tests,
  not measured here.
- OpenTelemetry tracing was disabled for load runs (sampling cost not measured). The
  case study used JFR, thread dumps and `pg_stat_activity`, not traces.
- Virtual-thread pinning and carrier utilisation were not measured.
- User service, login/register limits and denylist writes were not loaded.
- "Recovery time" uses 1 s buckets and a 95% threshold; it cannot resolve sub-second
  recovery.

## 8. Rerun

```sh
export JAVA_HOME=$HOME/.local/jdks/temurin-21/Contents/Home
scripts/t5-governance.sh --smoke                    # ~1 min, baseline only
scripts/t5-governance.sh --suite=matrix             # ~45 min, 8 faults x on/off x 3
# case-after was run with Listing hikari.connection-timeout=1000 (commit 667963e, since reverted);
# case-after-3s with 3000 set locally. Re-apply the value before rerunning either.
scripts/t5-governance.sh --suite=matrix --faults=baseline,pool --out=case-after
scripts/t5-governance.sh --suite=algorithms         # ~6 min
scripts/t5-governance.sh --suite=threads            # ~17 min (overload replays included)
python3 -m unittest scripts/tests/test_t5_report.py
```

The script packages the services, runs the standalone `T5Experiment` main (never
part of `./mvnw verify`), appends host/Docker facts to `environment.txt` and
regenerates `summary*.md/csv` and `pool-timeline.csv` with `scripts/t5-report.py`.
`--jfr` additionally records JFR on listing-a during the pool fault. Under the 96 MiB
Metaspace cap that can cause Metaspace OOM (§6), so it is off by default. Summarise
recordings and dumps with `scripts/t5-jfr-parks.py` and `scripts/t5-thread-dump.py`. Experiments bind only
127.0.0.1:23080–23089 plus Testcontainers' random ports. Runtime logs, thread dumps
and JFR files go to `target/t5-runtime/` (not committed).
