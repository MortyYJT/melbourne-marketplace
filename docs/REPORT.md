# Melbourne Marketplace — technical report (T1–T5)

Status: **M5-05 final report**, written from merged evidence on main b6f7746.

- All five topics now have merged evidence. T1 and T2 round 2 come from
  [t1-t2-round2.md](experiments/t1-t2-round2.md); T5 includes the merged M5-02F fixes (its
  single re-probe is test-verified, not load-measured).
- Resume wording is drafted separately in [RESUME-DRAFT.md](RESUME-DRAFT.md) for the
  owner's review. It is a draft, not final text.

Every number below is copied from the linked report. Where a report gives a range or
a qualifier, it is kept. Ranges marked "across uniform and Zipf" are the union of the
report's per-distribution ranges. All experiments are local (laptop, Docker Desktop) unless stated.
None is a capacity claim for the public server.

System overview: [ARCHITECTURE.md](ARCHITECTURE.md). Learning notes: [`docs/learning/`](learning/).

| Topic | Question | Main evidence | State |
| --- | --- | --- | --- |
| T1 | One listing, many buyers: exactly one trade? | [m3-06-concurrency.md](testing/m3-06-concurrency.md), [t1-t2-round2.md](experiments/t1-t2-round2.md) | correctness suite and 10,000-request round merged |
| T2 | Do Trade's events reach Listing exactly in effect, through faults? | [t2-round1.md](experiments/t2-round1.md), [t1-t2-round2.md](experiments/t1-t2-round2.md) | rounds 1 and 2 merged |
| T3 | What does a two-level cache buy, and at what staleness? | [t3-cache.md](experiments/t3-cache.md) | merged |
| T4 | PostgreSQL vs Elasticsearch search, and CDC correctness | [t4-search.md](experiments/t4-search.md) | merged (local only) |
| T5 | Does traffic governance protect normal traffic under faults? | [t5-governance.md](experiments/t5-governance.md), [m5-02f-remeasure.md](experiments/m5-02f-remeasure.md) | T5 and M5-02F merged |

---

## T1 — Trade concurrency on a unique listing

**Problem.** A second-hand listing is a single unit. Concurrent accepts, unpublish,
payment vs timeout, cancellation and late commands must never produce two active
trades or move money inconsistently (PRD §3.4, INV-01..08).

**Design chosen.** Trade's PostgreSQL row is the only authority
([ADR-002](adr/ADR-002-tradability-authority.md)):
- An accept takes a pessimistic row lock on the authority row (`SELECT … FOR UPDATE`) and then
  applies a version-guarded conditional `UPDATE tradable_listings … WHERE status='ELIGIBLE'
  AND version=?`, in the same transaction as the trade insert and its outbox events.
- The partial unique index `one_active_trade_per_listing` is a second line of defence.
- Commands are idempotency-keyed with leases, so a crashed caller's claim is fenced
  ([ADR-006](adr/ADR-006-idempotency.md)).

**Alternatives.** A Redis lock or a Redis Lua pre-reservation with asynchronous order
creation (the PRD's T1-V2) was not adopted; [ADR-003](adr/ADR-003-trade-states.md) would be
revisited if it were. The suite includes an expired Redisson holder that resumes and cannot
steal the reservation, to show that the database, not a lock, arbitrates.

**Evidence, part 1: deterministic races.** [m3-06-concurrency.md](testing/m3-06-concurrency.md):
- `OrderedRace` forces each ordering deterministically, using a held authority row and
  observed lock waits. "No sleeps or random repetitions choose the winner."
- The suite covers every PRD §3.4 race, including real Listing HTTP and RocketMQ
  send/consumer-ACK uncertainty.
- Default command: PASS, 137 tests, zero failures/errors/skips, 116.22 seconds.
- `-Pconcurrency-mq`: PASS, 137 tests, zero failures/errors/skips, 138.12 seconds.
- "No production correctness bug was found." The report states its durations are not
  throughput measurements.

**Evidence, part 2: 10,000 competing requests on two Trade instances.**
[t1-t2-round2.md](experiments/t1-t2-round2.md), raw data in
[results/t1-round1/](experiments/results/t1-round1/).
- **Setup:** two Trade JVMs and one pinned PostgreSQL 17 (CPUs 2,3, 1 GiB, 256 MiB
  /dev/shm), real HTTP, round-robin across instances. Each repetition fires 10,000
  requests in four batches of 2,500 (single hot listing; 250 listings × 10 offers;
  duplicate keys; pay/cancel races). The load is open loop, with latency measured from
  each request's scheduled send. Warm-up plus 3 repetitions per arrival rate; 239 s in
  total. Governance (T5) was off so it could not hide contention.
- **Correctness: every batch of every repetition passed.** Exactly one Trade per
  contested listing, with every loser `409 LISTING_LOCKED`; duplicate keys returned the
  same trade ID or `REQUEST_IN_PROGRESS`; every pay/cancel race ended CANCELLED with
  exactly one refund when payment won; all 100 late accepts after the sale got
  `LISTING_SOLD`; `TradeInvariants` passed on every listing. 0 errors, 0 timeouts,
  0 deadlocks, 0 throttled periods, no claim left IN_PROGRESS.

Median (min–max) of three repetitions:

| Rate | Batch | Completed/s | Effective/s | P50 ms | P95 ms | P99 ms | Peak lock waiters | PG CPU % |
|---:|---|---:|---:|---:|---:|---:|---:|---:|
| 1,000/s | single-listing | 999.6 (999.6–999.7) | 0.4 | 3.1 (2.8–33.1) | 10.0 (8.4–90.0) | 33.4 (12.1–120.8) | 17 (4–18) | 46 |
| 1,000/s | distributed | 999.5 (996.1–999.7) | 99.9 | 3.2 | 7.9 (7.4–10.9) | 18.2 | 0 | 48 |
| 1,000/s | duplicate-keys | 1,000.0 | 100.0 | 1.6 | 6.5 (6.1–7.9) | 9.6 (9.1–35.8) | 0 | 29 |
| 1,000/s | pay-cancel | 998.0 | 754.9 (738.6–795.6) | 8.1 | 16.4 (12.4–30.6) | 33.9 | 3 | 100 |
| 4,000/s | single-listing | 1,183.9 (1,135.8–1,202.1) | 0.5 | 806 | 1,460 (1,431–1,561) | 1,534 | 18 | 64 |
| 4,000/s | distributed | 2,107.3 (1,908.3–2,135.3) | 210.7 | 359 | 630 (611–742) | 781 | 0 | 118 |
| 4,000/s | duplicate-keys | 3,311.7 (3,061.1–3,382.3) | 331.2 | 124 | 302 (286–359) | 413 | 1 | 101 |
| 4,000/s | pay-cancel | 1,372.0 (1,320.0–1,385.7) | 1,191.4 | 659 | 1,188 (1,167–1,249) | 1,265 | 1 | 152 |

- **1,000/s is below capacity for every batch**, including 2,500 accepts on one listing:
  completed throughput equals the arrival rate, and P95 stays under about 16 ms (median
  of repetitions). One repetition of single-listing showed a 90 ms P95 (P50 33 ms), so the
  hot-row case has the widest spread.
- **4,000/s is overload.** Completed throughput is bounded at about 1,180/s on one hot
  listing, 2,100/s across 250 listings, 3,300/s for duplicate keys and 1,370/s for
  pay/cancel. Still nothing fails or is wrongly accepted.
- **The 4,000/s latencies are not steady-state percentiles.** They come from a
  2,500-request burst (0.625 s of arrivals at 4,000/s) and show how far a short overload
  backs up. The throughput ceilings (requests over the batch makespan) are unaffected.
- **The hot-row ceiling is about 1,180/s and includes the host↔Docker Desktop round trip**
  of every lock holder (about 0.3–0.7 ms per probe in these runs), so a server in the
  same network segment as its database will differ.
- **The hot-row limit is lock serialization, not database CPU.** On the single listing, PG
  used about 0.64 of one core while 18 backends waited on the row lock. Mean time in the
  authority `SELECT … FOR UPDATE` was about 13.5–14 ms at 4,000/s. At 1,000/s it was
  0.6–0.8 ms in two repetitions and 13 ms in the first, the same repetition with the
  90 ms P95, so the hot row can queue even at 1,000/s.

**Alternatives.** A Redis Lua pre-reservation with asynchronous order creation (PRD T1-V2)
was **not built**, and an optimistic-only V1 was **not compared**: the code has no such
variant and the step added none. T1 measured V0 only and recorded the lock-wait and DB-load
evidence that a V2 proposal would need. The report states that this run does not justify
building V2 by itself. [ADR-003](adr/ADR-003-trade-states.md) would be revisited if it were
built. A test-only expired Redisson holder that resumes cannot steal the reservation, to show
that the database, not a lock, arbitrates.

**Cost.** Every accept takes a row lock on the authority row and writes trade, offer, outbox
and idempotency rows in one transaction. Measured: on a hot listing every loser queues for
the row lock and a pool connection before being rejected, which is where the roughly
1,180/s ceiling comes from; PG CPU was not the limit there.

**Limits.**
- One host, with the Trade JVMs and load driver unpinned on macOS (each Trade JVM used
  0.34–1.6 cores per batch); synthetic listings; one Hikari pool size (10 per instance);
  two arrival rates, not a sweep.
- The pay/cancel pair arrives 1 ms apart, so the server decides the order.
- Timeout-vs-payment and accept-vs-unpublish races are not repeated at 10,000 scale; they
  stay covered deterministically by M3-06. Crash windows there use forced SQL failures and
  fenced stale callers, not OS/JVM kills.
- Invalid attempts, disclosed in the source: two earlier formal T1 runs the same day were
  discarded, because the child Trade JVMs had the test classpath and Trade's MyBatis
  package scan started stray Testcontainers inside them. Only the clean rerun is committed.

---

## T2 — Reliable events (transactional outbox → RocketMQ → inbox)

**Problem.** Trade's authority changes must reach Listing's public projection despite broker
outages, consumer outages, duplicates, lost ACKs and publisher restarts, without duplicate
side effects.

**Design chosen** ([ADR-008](adr/ADR-008-outbox.md)):
- Trade writes events into its outbox in the business transaction.
- A poller claims rows with `FOR UPDATE SKIP LOCKED` and a lease, then sends them to RocketMQ.
- Listing's inbox deduplicates by event ID in the same transaction as the projection update.
- Listing applies only newer versions, so out-of-order snapshots are safe.

**Alternatives.** Publishing to MQ inside or after the business transaction without an outbox
loses or invents events on a crash. CDC-based relay is used for search (T4), not for these
domain events.

**Evidence, round 1.** [t2-round1.md](experiments/t2-round1.md): 200 real Trade records per
fault, six faults, 1,200 Trades, 8,400 outbox records and 3,600 Listing projection events.
- Formal rerun: PASS, six cases in 478 seconds. All six reconciled within their 180-second
  recovery windows, and all 1,200 Trades passed the DB invariant checker.
- Unprocessed / unsent / duplicate effects after recovery: **0 / 0 / 0** in every case.

| Fault | Recovery s | Extra outbox attempts | First consumer-commit latency P99 ms |
| --- | ---: | ---: | ---: |
| broker-down | 34.687 | 4831 | 89380.665 |
| consumer-down | 16.505 | 0 | 31607.418 |
| duplicate | 9.443 | 0 | 7212.736 |
| producer-ack | 7.171 | 25 | 6554.046 |
| consumer-ack | 0.560 | 0 | 7213.645 |
| trade-restart | 51.082 | 5 | 27971.907 |

**Evidence, round 2.** [t1-t2-round2.md](experiments/t1-t2-round2.md), raw data in
[results/t2-round2/](experiments/results/t2-round2/).
- **Setup:** real business transactions through the Trade beans, two publisher JVMs running the
  production outbox publisher, the packaged Listing JVM as consumer, RocketMQ 5.3.2. The scale
  phase writes **100,002 outbox rows** (14,286 trades × 7 events), of which **42,858** are
  tradability projection events the Listing consumer must process. Each fault phase uses
  1,000 trades (7,000 outbox rows, 3,000 projection events). Three repetitions of every phase;
  the outbox-FAILED drill ran once. Values are the median (min–max).
- **Correctness: all 31 phase runs passed.** In every run, within its recovery window (180 s
  after the repair action), unsent outbox rows, missing and extra processed event IDs,
  duplicate business side effects, projection regressions and leftover FAILED rows were all
  zero. `TradeInvariants` passed on every trade, and every Listing projection equals the Trade
  authority (AVAILABLE, v3).

| Phase | Reps | Repair→drained s | Outbox retries | Duplicate deliveries | Publish/s | E2E P50 s | E2E P95 s | Reordered listings |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| scale | 3 | 166 (154–167) | 0 | 0 | 444 (336–484) | 96.9 (90.1–103.4) | 159.2 (147.2–161.2) | 0 |
| crash-before-send | 3 | 56 (50–57) | 8 (3–10) | 0 | 117 | 8.6 (8.3–13.9) | 13.4 (12.9–18.4) | 3 (0–10) |
| crash-before-writeback | 3 | 56 (53–57) | 8 (6–8) | 1 | 117 | 10.5 (8.5–12.0) | 16.0 (13.5–16.7) | 1 (0–4) |
| broker-down | 3 | 43 (23–44) | 31,948 (20,417–34,360) | 0 | 223 (221–360) | 83.6 (69.8–86.3) | 96.0 (81.1–96.4) | 499 (465–506) |
| lost-send-ack | 3 | 14 (12–16) | 25 | 25 | 303 (278–457) | 8.8 (6.4–9.3) | 13.3 (11.4–15.1) | 0 |
| consumer-crash-before-commit | 3 | 19 (12–22) | 0 | 0 | 315 (301–462) | 18.6 (9.1–22.0) | 18.8 (11.4–22.6) | 0 |
| consumer-crash-after-commit | 3 | 17 (8–24) | 0 | 12 (10–18) | 334 (330–471) | 37.1 (33.5–43.0) | 37.6 (33.6–44.2) | 0 |
| consumer-retry-dlq | 3 | 1 | 0 | 0 | 349 (279–460) | 7.8 (6.4–8.4) | 12.0 (11.3–12.5) | 3 (1–3) |
| out-of-order | 3 | 15 (14–17) | 1,000 | 0 | 309 (281–411) | 9.8 (8.8–11.3) | 17.9 (14.6–19.6) | 1,000 |
| duplicate | 3 | 13 (12–14) | 0 | 3,000 | 322 (318–471) | 7.7 (6.2–7.9) | 11.8 (11.0–12.7) | 0 |
| outbox-failed-replay | 1 | 1 | — | 0 | 8 | 6.8 | 11.5 | 0 |

What the phases showed:
- **Scale (100,002 events, no limit hit).** Publishing held 336–484 events/s. The
  single-threaded Listing consumer was the bottleneck: 42,858 events took 3.5–5 minutes end to
  end, so up to 35k projection events were queued at once. **End-to-end P95 of 147–161 s is
  consumer queueing, not publish delay.**
- **Crash before send / before write-back.** Recovery waited for the real 60 s lease
  (repair→drained 50–57 s). Before-send: 0 consumer deliveries until the resend, then exactly
  one. Before-write-back: the already-sent event was redelivered with the same ID (1 duplicate
  delivery), applied once.
- **Broker down.** A 60 s outage caused 20k–34k backoff retries across the 7,000 rows. After the
  restart everything drained in 23–44 s. Nothing was lost or duplicated.
- **Real broker redelivery.** Consumer crash before commit: all 3 held events had no inbox row
  after the kill, each had been published exactly once, and all 3 were committed after restart.
  Consumer crash after commit: 10–18 events were delivered again and skipped by the inbox;
  duplicate effects 0.
- **ACK failure → retries → DLQ → replay.** Five listings' transactions failed; all 15 of their
  events reached the dead-letter topic in 70–94 s (reconsume count 17), because the test broker
  uses a 1 s retry ladder instead of the default; production would take hours. Their bodies were
  republished with unchanged event IDs and each was applied once.
- **Out of order / duplicates.** 1,000/1,000 listings had their v3 cancellation overtake the v2
  reservation: 0 regressions, 0 duplicate effects. All 3,000 projection events republished with
  unchanged IDs: 3,000 duplicate deliveries, 0 effects.
- **Outbox FAILED and replay (once).** Five v1 snapshots reached FAILED through the production
  backoff after 821 s (13.7 min); `replay-outbox.sql` requeued each with its event ID and payload
  unchanged, and all were applied once within 1.2 s. A timer-driven correctness drill with a
  single repetition, not a performance measurement.

**Cost.** Each Trade produces seven events. Broker recovery included backoff tails (round 1: 4,831
extra outbox attempts; round 2: 20k–34k retries), not just broker boot time. Restart recovery waits
for the real 60-second lease. The publish rate is conditional on the 25 ms poll and two
publishers: the production default of a 1 s poll with batches of 10 caps one instance at about
10 events/s.

**Limits (from the reports).**
- Local, one host with host-run JVMs; one queue per topic and one consumer process with a single
  effective thread; no confidence interval, production SLO or universal exactly-once promise.
- **Repetition 2's scale-phase performance is possibly contended.** The host load average at its
  start was 10.47/9.58/8.41 for an unknown reason (publish rate 336/s, seed 132 s). The medians
  and ranges include it; correctness is unaffected.
- The broker retry ladder is shortened for the whole run. Test-only audit triggers and indexes add
  writes to every send, inbox insert and projection update, so figures are not production capacity.
- **DLQ replay has no production tool.** The documented outbox replay SQL covers only FAILED rows;
  a SENT row that dead-lettered at the consumer needs the harness's own republish. That is a
  finding in itself.
- Not covered: broker disk loss, power loss, PG failover, multiple consumer instances, or outages
  longer than the backoff ladder (except the FAILED drill).
- Invalid attempts, disclosed in the source: two earlier T1 runs and the T2 pilot were contaminated
  by the harness's own child-JVM classpath; one repetition-3 attempt was interrupted by a slow
  unindexed reconciliation scan; another was lost to a stray consumer process. Only the clean
  invocations are committed.

---

## T3 — Multilevel listing-detail cache

**Problem.** Public listing detail is read far more than it changes. A cache must cut database
reads without serving a listing past its change for long, and must never be trusted for
key writes.

**Design chosen** ([ADR-010](adr/ADR-010-listing-cache.md), group E):
- Caffeine L1 (1 s, 1,000 entries) plus a Redis L2 on `cache-redis`.
- L2 fills are fenced by Redis-TIME tokens and a `read_version` revision.
- Per-instance pub/sub invalidation, L1 single-flight, and a Redisson rebuild mutex.
- Writes (PATCH/archive) re-check PostgreSQL. The target is a 7 s cache-added staleness bound.

**Alternatives measured** (A–D are test-only ablations):

| Group | Read path |
| --- | --- |
| A | PostgreSQL for every read |
| B | Redis cache-aside, 5 s TTL |
| C | Caffeine 1 s/1,000 entries + B |
| D | C + per-instance request merging |
| E | production (ADR-010) |

**Evidence.** [t3-cache.md](experiments/t3-cache.md): 60 cases, 104,259 reads, 5,762
committed fixture writes, two Listing application contexts in one JVM.
- **Hit rate:** E baseline combined L1/L2 hit fractions were **85.9% uniform** and
  **90.6% Zipf**. **The PRD's 95% hotspot reference was not reached.**
- **No speedup was measured.** Achieved rates stayed within 171.2–175.0 reads/s (range
  across all groups, uniform and Zipf), because pacing capped them. E baseline Zipf P99 was **5.600–5.828 ms**, versus A's
  **2.331–2.444 ms**: "low median latency is not a tail-latency win".
- **Staleness:** E recorded zero post-start regressions beyond 7 s. Its largest post-start
  stale window was **2,908 ms** during a Redis pause; loss of one subscriber reached
  **848 ms**, and the cold-start case **0 ms**.
- **Literal completion criterion not satisfied:** E had two beyond-bound regressions,
  one held pre-commit request per distribution, up to 8,016 ms old at completion
  (ADR-010's in-flight-read exception).
- **Writes:** all 20 real PATCH/archive guard probes rejected RESERVED rows despite the
  earlier AVAILABLE view.

**Cost.**
- Redis commands per run (range across uniform and Zipf): B 1256–1336, E 4169–6820.
- A Redis pause raised E P99 to 342.926–346.105 ms.
- D's mutex and E's protocol cost more Redis commands and do not improve capped throughput.

**Limits.**
- Only baseline cases had two repetitions; each fault ran once per distribution, at one
  modest catalogue size, in a shared JVM.
- The load was closed-loop and capped, so no maximum sustainable throughput or SLO is
  established.
- No large-catalogue, crash, partition, HTTP or open-loop test.

---

## T4 — Search: PostgreSQL vs Elasticsearch, and CDC

**Problem.** Public search needs text, filters and geo distance at growing catalogue sizes.
A derived index must converge with PostgreSQL after faults.

**Design chosen** ([ADR-011](adr/ADR-011-search-cdc.md); **local only**: the shared server has
no Elasticsearch memory budget, so the gateway's search route is off there):
- An Elasticsearch 8.17.4 read model fed by embedded Debezium from Listing's WAL.
- The index version is `read_version`, applied as an external version.
- Each item is acknowledged before the offset advances.
- A generation rebuild completes with an alias swap.

**Alternative measured.** A PostgreSQL baseline (English FTS GIN index, partial newest
B-tree, pinned centroids) runs the same `SearchQuery`.

**Evidence.** [t4-search.md](experiments/t4-search.md) (mixed closed-loop load, 8 clients, 20 s,
warm caches):

| Rows | Engine | P95 ms | P99 ms | Achieved reads/s |
| ---: | --- | ---: | ---: | ---: |
| 10,000 | es | 19.00 | 28.38 | 856.1 |
| 10,000 | pg | 14.22 | 20.04 | 1080.5 |
| 100,000 | es | 10.48 | 13.56 | 1226.2 |
| 100,000 | pg | 104.61 | 129.95 | 189.0 |
| 1,000,000 | es | 26.05 | 31.58 | 577.2 |
| 1,000,000 | pg | 1854.46 | 2057.82 | 13.4 |

- ES met the candidate 100 ms mixed-query P95 at all three scales. PG met it at 10k,
  narrowly missed it at 100k and missed by more than an order of magnitude at 1M.
  At 10k the engines were comparable; that "is not a meaningful PG win".
- **The 1M PG figure is saturated closed-loop latency, not per-query cost.**
- **PostgreSQL plan-cache effect:** after five executions pgjdbc uses server-side prepared
  statements, and PostgreSQL may keep a generic plan. At 1M, geo-distance took 2272.74 ms
  with the generic plan vs 313.70 ms custom, and filters-newest 114.38 ms vs 11.08 ms. The
  single-client loop settled on generic plans, so its geo median was higher than the
  8-client one.
- **Disabling parallel workers did not help at 1M** (mixed P95 3.31 s).
- **Commit-to-searchable:** 180 samples; visibility P95 was about 1.05–1.10 s,
  independent of the much smaller query times.
- **CDC faults at 10k** (archive, duplicate-out-of-order, kill-backlog, partial-429,
  partial-503, rebuild): missing / extra / changed = **0 / 0 / 0** in all six. The
  concurrent rebuild held its SHARE lock for 636 ms.

**Cost.**
- ES peak PSS was 990.4–1036.9 MiB, in a 1,280 MiB container, vs PG 82.9–306.0 MiB.
- At 1M the ES store is 175.36 MiB, on top of PG's 828.63 MiB, which ES does not replace.
- Search becomes eventually consistent, about 1 s behind commit (P95).
- The memory budgets were not equal (PG 768 MiB plus 256 MiB /dev/shm).

**Limits.** Not measured:
- fault recovery at 100k/1M, arbitrary physical deletes, and lost offset/ES volumes;
- longer outages, failover, and random-arrival/open-loop traffic;
- cold-cache runs, and PG with a memory budget equal to ES's.

Each scale is one achieved load point without repeated-run variance.

---

## T5 — Traffic governance and performance diagnosis

**Problem.** Hot listings, slow or dead downstreams, pool saturation and Redis faults can
cascade across services. Rejections must be counted separately from errors, and a low P99
bought by rejecting traffic does not count.

**Design chosen** ([ADR-012](adr/ADR-012-traffic-governance.md); on in production):
- Gateway Redis token buckets (fail open) and per-gateway Sentinel caps.
- Per-instance hot-key limits for listing detail and offers.
- A Listing → Trade 8-call bulkhead and a circuit breaker.
- Time budgets (gateway 3.5 s per route, Listing → Trade 1.5 s read) and no added retries.

**Alternatives measured.**
- Fixed window vs sliding log vs the production token bucket (limit 50 per 1 s).
- Platform vs virtual threads on an IO-bound path.

**Evidence.** [t5-governance.md](experiments/t5-governance.md): 48 matrix runs (8 faults ×
on/off × 3), two Listing JVMs + Trade + Gateway, 40 logical ops/s open-loop mix. Every audit
had 0 violations.

| Fault | Finding (governance on vs off) |
| --- | --- |
| baseline | no measurable latency difference (P99 66 ms off vs 67 ms on); gateway CPU rose 8% (5.74 → 6.21 s per window) |
| hot listing | rejected 33% of hot reads and 59% of hot offers with 429; "bought nothing measurable for non-hot traffic" (L1 absorbed the hot ID) |
| slow Trade 1.2 s | governance made publishing **worse**: breaker + bulkhead failed most publishes fast (publish 18.8%, storm 14% success) instead of succeeding in 1.2 s |
| Trade timeout 2 s | both arms failed every publish; governance turned 1.5 s failures into 12 ms failures (P50) |
| Trade down | failures fast in both arms; recovery 3.0 ± 2.6 s with governance vs 0 without |
| pool saturation (table lock) | identical in both arms; Tomcat 48–50/50 busy, Hikari 33–36 waiters |
| limiter Redis hung | failed open (0 errors), but single-call P50 rose to ~180–190 ms and a 4-call trade flow reached 795 ms P50 |
| listing-cache Redis hung | both arms ~350 ms extra per detail/publish, SQL fallback, nothing failed |

- **Rate-limit algorithms:** fixed window admitted 2× the limit within 100 ms at a window
  edge (100 in 1 s). The sliding log never exceeded 50 but used 840–848 bytes per key. The
  token bucket admitted 99 in the first second of `steady-2x` (its burst on top of the rate).
- **Threads (400 ms Trade delay; 20 threads per instance chosen to reach the ceiling,
  production uses 50; governance off):** at 160/s, 2 × 20 platform threads completed only
  **32% (766/2400)**, because Listing kept executing requests the gateway had already
  abandoned. The source calls this overload collapse without admission control, not a
  thread-model property alone. Virtual threads completed 2400/2400, but peak concurrent
  Trade calls rose to 70–84: the limit moved downstream.
- **Diagnosis case: located, fix measured worse, reverted.**
  - Located with thread dumps, JFR (205–252 s of Tomcat park time per run in Hikari
    acquisition), `pg_stat_activity` and EXPLAIN: under an 8 s table lock, DB-bound requests
    waited (Hikari default 30 s) far beyond the gateway's 3.5 s budget, exhausting Tomcat.
  - Bounding pool acquisition to 1 s kept Tomcat under half busy but cut non-hot success
    from 87.0 ± 0.6% to 78.5 ± 0.1%. A 3 s variant scored 85.0 ± 0.4%.
  - The change was reverted (a8554d0): **neither shorter bound tested (1 s, 3 s) improved user outcomes; the 30 s default was
    best of the three.**
- **Metaspace (operations).** Locally, Listing reached 91.4–93.6 MiB of the 96 MiB cap, and
  JFR caused Metaspace OOM in 2 of 3 governed environments. In production Listing used
  90.1 MiB after 4 h. Main commit b55d87c raised the cap to 128m.

**M5-02F fixes (merged; [m5-02f-remeasure.md](experiments/m5-02f-remeasure.md)).**
Changes:
- breaker on failures only;
- DB unavailable → 503 with `Retry-After`;
- 1 s limiter skip after a failure, then a single-request re-probe (added after review).

Same harness, 3 repetitions, 30 audits with 0 violations:
- Slow Trade, governance on: normal publish success during the fault 18.8% → 67.7%, storm
  14% → 49%, recovery 3,670 ± 3,200 ms → 0. The remaining failures are bulkhead 503s.
- Trade timeout: protection kept (publish P50 14 / 17 ms).
- Limiter hung, measured on the pre-CAS version: P50 175–191 ms → 12–19 ms; whole-run P99
  830 ± 19 ms → 223 ± 2 ms. That version still sent every request arriving when the skip
  window expired to Redis: 132 of 864 single-call operations (15.3%) took over 150 ms
  (0 of 864 with governance off), and 14 of 96 trade flows. The single-request re-probe
  that replaced it is test-verified, not load-measured.
- Table lock: the Listing 500s (22 / 30) became 0; success unchanged.

**Cost.**
- Governance rejects real hot-key traffic.
- The breaker extends outages by its 5 s open window.
- The bulkhead still rejects publishes when Trade is slow but healthy.
- A hung limiter Redis still costs a 200 ms deadline on the requests that reach it: measured
  as 15.3% of single-call operations in the pre-CAS version. With the single-request
  re-probe, at most one request per window should pay it after the first failure (calls
  already in flight when Redis hangs each pay up to 200 ms once); this is unmeasured under load.

**Limits.**
- One host and a co-located generator, at a modest 40 ops/s.
- MQ was off, so asynchronous projection was not covered.
- One gateway; per-instance caps; virtual-thread pinning and tracing overhead were not
  measured.
- Small-sample per-class percentiles are maxima.
- Absolute latencies do not transfer to the server. The mechanisms do: production uses the
  same 50 Tomcat threads, pool of 5 and timeouts.

---

## Negative and null results (kept on purpose)

- T1: V1 (optimistic-only) was not compared and V2 (Redis Lua) was not built; the 10,000-request
  run does not justify building V2 by itself. The 4,000/s latencies are a burst, not steady state.
  Two earlier formal T1 runs were discarded as contaminated by the harness.
- T2: the Listing consumer is effectively single-threaded and was the bottleneck at scale, so the
  scale-phase end-to-end P95 (147–161 s) measures queueing. DLQ replay has no production tool.
  Repetition 2 of the scale phase is possibly contended.
- T3: no throughput or latency improvement was measured, and E's hit rate (85.9% / 90.6%)
  missed the 95% reference.
- T4: at 10k PostgreSQL was as good as Elasticsearch. Its 1M results are dominated by memory
  limits and generic-plan regressions, not by the engine alone.
- T5: governance hurt publish success under a slow-but-healthy Trade (fixed in M5-02F;
  re-measured 18.8% → 67.7% publish success), and the hot-key caps showed no non-hot benefit.
- T5: the one case-study optimisation (Hikari 1 s) measured worse and was reverted.
