# Resume draft — for the owner's review (not final)

Status: **draft**, written from merged evidence on main b6f7746. Nothing here is submitted
text. The owner decides what to keep, rewords it, and must be able to explain every line.
PRD §10: keep 4–5 evidence-backed highlights, never describe unimplemented techniques as done,
label local benchmarks and synthetic data honestly, and drop a topic that showed no real benefit.

Every number below is copied from a merged experiment document and links to it
([REPORT.md](REPORT.md) has the full context). Where a source gives a qualifier, it is kept.

**Title line:** Melbourne Marketplace | local C2C second-hand marketplace | Java backend (personal project)

**Conditions that apply to every bullet** (state them once on the resume, e.g. a footnote or a
one-line project description): all experiments ran on one Apple-silicon laptop with Docker Desktop;
data is synthetic; payments are simulated; services run as a single-node deployment. Four Spring
Boot services run on a small shared server; Search/Elasticsearch/CDC ran locally only.

**Wording rules used below.** Verbs are "implemented", "verified", "measured", "found" — not
"optimised" or "improved". A percentage or ratio appears only where the source measured a before
and an after, and then both numbers are shown.

## 1. Ranking by strength of evidence

| Rank | Topic | Why | Recommendation |
| ---: | --- | --- | --- |
| 1 | T2 reliable events | Largest scale (100,002 outbox rows), nine fault phases plus a FAILED drill, 3 repetitions, real broker redelivery, 31 of 31 phase runs reconciled to zero; plus round 1 | **Keep** |
| 2 | T1 trade concurrency | 10,000 competing requests on two Trade instances, every batch of every repetition correct, plus a 137-test deterministic race suite | **Keep** (claim correctness, not throughput) |
| 3 | T4 search and CDC | Real measured comparison at 10k / 100k / 1M rows and six CDC fault drills at 10k; caveats on memory budgets and single runs | **Keep** |
| 4 | T5 traffic governance | A 48-run on/off fault matrix with an honest negative result, a diagnosed bottleneck whose fix was reverted, and a later fix with a measured before/after | **Keep** (the story is "measured, found it hurt, fixed it") |
| 5 | T3 multilevel cache | **No speedup was measured**; hit rate 85.9% / 90.6% missed the 95% reference; only the correctness protocol is evidenced | **Drop as a headline.** Mention in an interview, or one correctness-framed clause at most (see 6) |

**Recommended set: 4 bullets (T2, T1, T4, T5).** PRD §10 allows fewer than five. A fifth bullet
would have to be T3, and its honest content is "correctness protocol, no performance gain",
which weakens the other four. If the owner wants five anyway, use the correctness-only wording in
section 6 and never a speedup claim.

---

## 2. T2 — Reliable events (rank 1)

**Bullet.** Implemented a transactional-outbox pipeline (Trade → RocketMQ → idempotent Listing
inbox) and verified it with fault injection: across 100,002 outbox rows (42,858 projection events)
and nine fault phases plus a once-run FAILED-row replay drill, all 31 phase runs ended with zero
unsent rows, zero missing or extra processed events, zero duplicate side effects and zero
projection regressions (local, single node, synthetic data).

**Exact evidence.**
- [t1-t2-round2.md](experiments/t1-t2-round2.md), raw data [results/t2-round2/](experiments/results/t2-round2/):
  100,002 outbox rows (14,286 trades × 7 events), 42,858 projection events consumed; each fault
  phase 1,000 trades (7,000 outbox rows, 3,000 projection events); three repetitions per phase,
  FAILED drill once.
- "All 31 phase runs passed." Within the recovery window (180 s after the repair action), unsent
  rows, missing/extra processed event IDs, duplicate effects, projection regressions and leftover
  FAILED rows were all zero; `TradeInvariants` passed on every trade.
- Faults covered: crash before send and before write-back (recovery waited for the real 60 s
  lease, repair→drained 50–57 s), 60 s broker outage (20k–34k backoff retries, drained in
  23–44 s), lost send ACK (25 events redelivered, applied once), real broker redelivery after
  consumer crashes, ACK failure to dead-letter queue (15 events, replayed once each with unchanged
  IDs), out-of-order (1,000 of 1,000 listings, 0 regressions), 3,000 duplicate deliveries with 0
  effects, and FAILED replay with unchanged event ID and payload.
- Round 1: [t2-round1.md](experiments/t2-round1.md), raw [results/t2-round1/](experiments/results/t2-round1/):
  1,200 Trades, 8,400 outbox records, six faults, 0 / 0 / 0 unprocessed, unsent and duplicate effects.

**State with it.** Local, one host, host-run JVMs, synthetic data; test-only audit triggers add
writes; the broker retry ladder was shortened to 1 s for the DLQ test; the publish rate depends on
a 25 ms poll and two publishers.

**Do NOT claim.**
- Exactly-once delivery in general (the design is at-least-once plus idempotent consumers).
- Throughput or latency numbers as production capacity. The scale phase's end-to-end P95 of
  147–161 s is **consumer queueing**: the Listing consumer is effectively single-threaded.
- That repetition 2 of the scale phase is clean: it is possibly contended (host load average 10.47/9.58/8.41).
- A production DLQ replay tool: none exists; the harness republished DLQ messages itself.
- Power loss, broker disk loss, PG failover, multiple consumers, long outages (not tested).

**Likely follow-ups.**
1. *Why at-least-once and not exactly-once?* The DB commit and the broker send/ACK are separate
   steps, so uncertainty must favour safe redelivery over loss. Event ID plus aggregate version make
   redelivery harmless: the inbox skips repeats and older snapshots cannot overwrite newer state.
2. *What happens if the publisher dies after sending but before marking SENT?* The row stays
   SENDING until its 60 s lease expires, another publisher resends it with the same event ID, and the
   consumer deduplicates it. Measured for the crash before write-back: recovery 53–57 s, 1 duplicate delivery, applied once.
3. *What would be wrong with this evidence?* The consumer is single-threaded, so end-to-end latency
   at scale measures queueing; one repetition may have run on a loaded host; the DLQ ladder was
   shortened; and DLQ replay has no production tool. Source: [t2 learning notes](learning/t2-reliable-events.md).

---

## 3. T1 — Trade concurrency (rank 2)

**Bullet.** Implemented the offer-accept path with PostgreSQL as the single authority for "can this
listing be traded" (pessimistic row lock `SELECT … FOR UPDATE`, a version-guarded conditional update,
a partial unique index, keyed idempotency with leases) and verified it with 10,000 competing requests
per run (4 batches of 2,500) across two Trade instances: in every batch of every repetition exactly
one trade was created per contested listing, with 0 errors, 0 timeouts and
0 deadlocks; a deterministic 137-test race suite covers the PRD's race inventory (local, synthetic data).

**Exact evidence.**
- [t1-t2-round2.md](experiments/t1-t2-round2.md), raw [results/t1-round1/](experiments/results/t1-round1/):
  four batches of 2,500 requests (one hot listing; 250 listings × 10 offers; duplicate keys;
  pay/cancel races), open-loop load, warm-up plus 3 repetitions at 1,000/s and at 4,000/s, 239 s in total.
- "Every batch of every repetition passed": one Trade per contested listing, every loser
  `409 LISTING_LOCKED`; duplicate keys returned the same trade ID; every pay/cancel race ended
  CANCELLED with exactly one refund when payment won; all 100 late accepts after the sale got
  `LISTING_SOLD`; no claim left IN_PROGRESS.
- At 1,000/s completed throughput equals the arrival rate in every batch (single-listing P95 10.0 ms,
  median of repetitions; one repetition 90.0 ms).
- At 4,000/s (overload) the hot listing completes about 1,180/s (1,183.9 median); nothing fails or
  is wrongly accepted. Cause: lock serialization on the authority row (PG used about 0.64 of one
  core while 18 backends waited), not database CPU.
- [m3-06-concurrency.md](testing/m3-06-concurrency.md): 137 tests pass in both modes (116.22 s and
  138.12 s); "No sleeps or random repetitions choose the winner."

**State with it.** Two Trade JVMs and one PostgreSQL on one laptop; synthetic listings; Hikari pool
10 per instance; two arrival rates, not a sweep; T5 governance switched off during the run.

**Do NOT claim.**
- "Handles 10,000 requests per second" or any QPS figure. The 10,000 is the number of *competing
  requests per repetition*, and on a hot listing only one wins (effective throughput 0.4–0.5/s).
- That the 4,000/s latencies are steady-state percentiles: they come from a 0.625 s burst.
- That the ~1,180/s ceiling transfers to the server: it includes the host↔Docker round trip.
- Any pessimistic-vs-optimistic comparison or a Redis-Lua reservation: V1 was not compared and V2 was not built.
- Crash windows beyond forced SQL failures and fenced stale callers (no JVM-kill experiment in M3-06).

**Likely follow-ups.**
1. *What prevents overselling?* The accept first takes a pessimistic row lock on the authority row
   (`SELECT … FOR UPDATE`), then applies a version-guarded conditional update (`ELIGIBLE → RESERVED`), with
   the partial unique index `one_active_trade_per_listing` as a second line, all in one local transaction;
   SOLD is terminal. This is not optimistic concurrency: losers queue for the row lock (follow-up 3).
2. *Why not just use a Redis lock?* An expired holder can resume; the DB guards must still reject its
   obsolete intent, and Redis cannot commit the Trade database atomically. A test-only expired Redisson
   holder shows that it cannot steal the reservation.
3. *Why did throughput cap at about 1,180/s?* Every loser queues for the row lock and a pool connection
   before being rejected. It is lock serialization, not CPU, and it includes the Docker round trip.
   Whether that demand is realistic is a product question; the run does not justify building V2.
   Source: [t1 learning notes](learning/t1-trade-concurrency.md).

---

## 4. T4 — Search and CDC (rank 3)

**Bullet.** Built a PostgreSQL → embedded Debezium → Elasticsearch search read model (external
versioning, per-item ACK before the offset advances, alias-swap rebuild) and measured it against a
PostgreSQL full-text baseline at 10,000 / 100,000 / 1,000,000 rows: under 8 closed-loop clients the
mixed-query P95 was 26.05 ms (ES) vs 1,854.46 ms (PG) at 1M rows, while at 10k the two were comparable
(PG 14.22 ms, ES 19.00 ms). The 1M gap is not a per-query cost: PG ran under a smaller memory budget
(768 MiB for 828.63 MiB of table and indexes, versus a 1,280 MiB ES container), the figure is saturated
closed-loop latency, and cached generic plans made it worse. Six CDC fault drills at 10k reconciled to 0 missing / 0 extra / 0 changed
documents, and commit-to-searchable P95 was about 1.05–1.10 s (local only, not deployed).

**Exact evidence.**
- [t4-search.md](experiments/t4-search.md), raw [results/t4-search/](experiments/results/t4-search/):

  | Rows | Engine | P95 ms | P99 ms | Achieved reads/s |
  | ---: | --- | ---: | ---: | ---: |
  | 10,000 | es | 19.00 | 28.38 | 856.1 |
  | 10,000 | pg | 14.22 | 20.04 | 1080.5 |
  | 100,000 | es | 10.48 | 13.56 | 1226.2 |
  | 100,000 | pg | 104.61 | 129.95 | 189.0 |
  | 1,000,000 | es | 26.05 | 31.58 | 577.2 |
  | 1,000,000 | pg | 1854.46 | 2057.82 | 13.4 |

- ES met the candidate 100 ms mixed-query P95 at all three scales; PG met it at 10k and missed it at
  1M by more than an order of magnitude.
- PostgreSQL plan-cache effect: at 1M, geo-distance took 2272.74 ms with the generic plan vs 313.70 ms
  with a custom plan; filters-newest 114.38 ms vs 11.08 ms.
- Six CDC fault cases at 10k (archive, duplicate-out-of-order, kill-backlog, partial-429,
  partial-503, rebuild): 0 / 0 / 0 in each; the concurrent rebuild held its SHARE lock for 636 ms.
- Commit-to-searchable: 180 samples; visibility P95 about 1.05–1.10 s.

**State with it.** Local only: the shared server has no Elasticsearch memory budget, so search is not
deployed. Closed-loop, 20 s warm runs, one run per scale (no variance estimate). ES had more memory:
a 1,280 MiB container vs PG's 768 MiB plus a 256 MiB /dev/shm.

**Do NOT claim.**
- "ES is N× faster" as a general result. The 1M PG figure is saturated closed-loop latency, not
  per-query cost, and partly a plan-cache and memory-budget effect. At 10k there is no meaningful PG win or loss.
- That PostgreSQL "cannot" search 1M rows: the report says this budget and plan cache could not.
- CDC recovery at 100k or 1M, physical deletes, lost offset or ES volumes, failover, cold-cache or
  open-loop behaviour (not measured). P99 over 60 visibility samples is the maximum.
- That the search feature is part of the public deployment.

**Likely follow-ups.**
1. *Why was PostgreSQL so slow at 1M?* Queueing under 8 clients on two pinned CPUs, plus plan choice
   (the plan cache kept generic plans 7–10 times slower than custom ones). The table plus indexes is
   828 MiB, which does not fit the page cache under the 768 MiB container cap (128 MiB `shared_buffers`), so
   each geo query reads about 62k 8-KiB heap blocks (~0.48 GiB) from outside shared buffers. I would name
   what to change (memory, `plan_cache_mode`, a stored tsvector or PostGIS design) for a separate run.
2. *Why can a 10 ms query return old data?* Query time and commit-to-visible are different clocks: CDC
   processing, ES acknowledgement and refresh all sit in between. I measured visibility separately (P95 about 1 s).
3. *What proves safe recovery after a crash?* A child JVM is killed after an ES write but before the
   ACK; restart replays that revision as an external-version conflict and reconciliation returns zero
   differences. The offset file is not required to stay byte-identical: it legitimately changes while an
   engine runs (heartbeat control records about every 10 s, always positions before any bad record). The
   invariant is that the stored offset never passes an unacknowledged record, shown by restarting and
   hitting that record again. Source: [t4 learning notes](learning/t4-search-cdc.md).

---

## 5. T5 — Traffic governance (rank 4)

**Bullet.** Implemented layered traffic governance (gateway Redis token buckets, per-instance hot-key
limits, a Listing→Trade bulkhead and circuit breaker, explicit time budgets) and measured it on versus off
in a 48-run fault matrix (3 repetitions, rejections counted separately from errors): found that the
breaker made publishing worse under a slow-but-healthy downstream (publish success 18.8% during the
fault), then removed the slow-call rule and re-measured 67.7% with recovery 3,670 ± 3,200 ms → 0 —
ungoverned publishing stayed at 100%, and the remaining governed failures are bulkhead 503s, so governance
still costs publishes under a slow Trade; a first hung-limiter fix cut single-call median latency from
175–191 ms to 12–19 ms, but whole-run P99 stayed at 223 ms with 15.3% of calls over 150 ms, and the
shipped single-probe version is test-verified only; 0 database-invariant violations in any run (local,
40 ops/s mixed load).

**Exact evidence.**
- [t5-governance.md](experiments/t5-governance.md), raw [results/t5-governance/matrix/](experiments/results/t5-governance/matrix/):
  48 runs (8 faults × governance on/off × 3), two Listing JVMs + Trade + Gateway; every audit 0 violations.
- Slow Trade (1.2 s): governed publish success 18.8%, storm 14%, recovery 3,670 ± 3,200 ms; governance off 100%.
- [m5-02f-remeasure.md](experiments/m5-02f-remeasure.md), raw [results/m5-02f-remeasure/](experiments/results/m5-02f-remeasure/):
  after the fix normal publish success during the fault 18.8% → 67.7%, storm 14% → 49%, recovery
  3,670 ± 3,200 ms → 0 (remaining failures are bulkhead 503s); 30 audits, 0 violations.
- Hung limiter Redis (governance on): P50 175–191 ms → 12–19 ms, whole-run P99 830 ± 19 ms → 223 ± 2 ms,
  measured on the pre-CAS version, which still sent every request arriving at window expiry to Redis
  (132 of 864 single-call operations, 15.3%, over 150 ms).
- Hot-key limits rejected 33% of hot reads and 59% of hot offers with no measured non-hot benefit.
- Diagnosis case: under an 8 s table lock, thread dumps, JFR (205–252 s of Tomcat park time per run in
  Hikari acquisition), `pg_stat_activity` and EXPLAIN located DB-bound requests waiting far beyond the
  gateway's 3.5 s budget. Bounding the wait to 1 s cut non-hot success from 87.0 ± 0.6% to 78.5 ± 0.1%
  (3 s: 85.0 ± 0.4%), so the change was reverted.
- Rate-limit algorithms: fixed window admitted 100 in 1 s at a boundary (limit 50); sliding log never
  exceeded 50 but used 840–848 bytes per key; the token bucket admitted 99 in the first second.
- Platform vs virtual threads (400 ms Trade delay): at 160/s, 2 × 20 platform threads completed 32%
  (766/2400) vs 2400/2400 for virtual threads, with peak concurrent Trade calls 70–84 vs 40.

**State with it.** Local, 40 logical ops/s open-loop mix, two Listing instances, one gateway, MQ off,
co-located load generator; Tomcat and Hikari sizes match production (50 threads, pool of 5).

**Do NOT claim.**
- That governance improved normal-traffic success or P99: baseline showed no measurable difference
  (P99 66 ms off vs 67 ms on, gateway CPU +8%), and under pool saturation both arms were identical.
- A throughput or latency "improvement" from the hot-key limits, or any production capacity figure.
- That virtual threads fixed the overload: the 32% is "overload collapse without admission control, not
  a thread-model property alone", and concurrency just moved downstream.
- That the single-request limiter re-probe was load-measured (it is test-verified only), or that the
  Hikari change helped (it was measured worse and reverted).
- That the numbers describe the shared server.

**Likely follow-ups.**
1. *Why did the circuit breaker make things worse?* It had a slow-call rule that opened on a Trade that
   was slow but still succeeding inside the read timeout, while Listing threads were mostly idle (peak 18–19 of 50 busy).
   Failures only now open it; a hung Trade is still covered by the 1.5 s read timeout, and the bulkhead
   bounds threads held by slow successes.
2. *What did the diagnosis case teach?* Cache hits never took a DB connection; they stopped because
   L2 entries expire after 4–5 s and 50 request threads were then all waiting on the pool. A shorter pool
   wait freed threads but turned late successes into failures, so I measured it and reverted it.
3. *Do virtual threads remove the need for pool sizing?* No. They remove the thread limit; the Hikari pool,
   the downstream and the bulkhead remain limits. Measured: 100% completion but 70–84 concurrent Trade calls.
   Source: [t5 learning notes](learning/t5-traffic-governance.md).

---

## 6. T3 — Multilevel cache (rank 5, recommend dropping as a headline)

**What it can honestly claim, if anything.** A correctness protocol, not a speedup:

> Implemented a two-level (Caffeine + Redis) listing-detail cache with version-fenced fills and
> verified its staleness behaviour across a 60-case fault matrix (104,259 reads): zero post-start
> regressions beyond the 7 s bound (largest post-start stale window 2,908 ms during a Redis pause);
> baseline hit rates were 85.9% (uniform) and 90.6% (Zipf).

**Exact evidence.** [t3-cache.md](experiments/t3-cache.md), raw [results/t3-cache/](experiments/results/t3-cache/):
60 cases, 104,259 reads, 5,762 committed fixture writes, two Listing application contexts in one JVM;
all 20 PATCH/archive guard probes rejected RESERVED rows.

**Why drop it as a headline.**
- No speedup was measured. Achieved rates stayed within 171.2–175.0 reads/s (range across all groups),
  because pacing capped them, and E baseline Zipf P99 was 5.600–5.828 ms against 2.331–2.444 ms for
  direct PostgreSQL.
- The PRD's 95% hotspot hit-rate reference was not reached (85.9% / 90.6%).
- The literal "no stale response" criterion is not satisfied: two held pre-commit requests were up to
  8,016 ms old at completion, permitted by ADR-010's in-flight-read exception.

**Do NOT claim.** Any QPS, latency or "reduced database load by N%" figure; "zero stale reads"; a 95%
hit rate; HTTP-level or multi-process behaviour (the run uses two contexts in one JVM, paced and closed-loop).

**Likely follow-ups (if it comes up).**
1. *Did the cache make reads faster?* Not measured: the load was capped and E's P99 was worse than
   direct PostgreSQL's. The evidence is that stale backfill is fenced and fault windows are bounded.
2. *Why not just `DEL` after commit?* A pre-commit reader can refill after that `DEL`; the token and
   version-floor protocol rejects that fill, even when a watermark is evicted.
3. *Does the mutex guarantee correctness?* No. It can expire or be evicted; DB authority plus conditional
   fill and L1 identity checks remain necessary. Source: [t3 learning notes](learning/t3-multilevel-cache.md).

---

## 7. Notes for the owner

- **Check against the PRD.** The PRD §10 placeholders asked for specific measured quantities per topic.
  Where a topic has no measured gain (T3, and T5's baseline), the draft says so instead of filling the slot.
- **Read before you submit.** For each kept bullet, be ready to explain the "Do NOT claim" list unprompted;
  an interviewer who finds one of those limits first will discount the rest.
- **Open evidence gaps** that would strengthen a bullet if the owner has time: a T1 optimistic-only
  comparison (V1) or a V2 build, which needs a production change; T4 fault recovery at 100k and 1M;
  a multi-threaded consumer rerun for T2's end-to-end latency; a load measurement of the single-request
  limiter re-probe.
- Nothing in this file is a statement of production performance; the public server runs code from main,
  release v0.10.0 (b6f7746), but none of these experiments ran against it.
