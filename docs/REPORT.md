# Melbourne Marketplace — technical report (T1–T5)

Status: **first half of M5-05**, written from merged evidence on main e47c06b.

- T1 and T2 still await their M5-04 rounds; the marked placeholders below will hold them.
- M5-02F is **pending review** and not merged.
- This report contains no resume bullets; those are drafted for the owner in M5-05 after T1/T2.

Every number below is copied from the linked report. Where a report gives a range or
a qualifier, it is kept. Ranges marked "across uniform and Zipf" are the union of the
report's per-distribution ranges. All experiments are local (laptop, Docker Desktop) unless stated.
None is a capacity claim for the public server.

System overview: [ARCHITECTURE.md](ARCHITECTURE.md). Learning notes: [`docs/learning/`](learning/).

| Topic | Question | Main evidence | State |
| --- | --- | --- | --- |
| T1 | One listing, many buyers: exactly one trade? | [m3-06-concurrency.md](testing/m3-06-concurrency.md) | correctness suite merged; 10k-request round pending (M5-04) |
| T2 | Do Trade's events reach Listing exactly in effect, through faults? | [t2-round1.md](experiments/t2-round1.md) | round 1 merged; round 2 pending (M5-04) |
| T3 | What does a two-level cache buy, and at what staleness? | [t3-cache.md](experiments/t3-cache.md) | merged |
| T4 | PostgreSQL vs Elasticsearch search, and CDC correctness | [t4-search.md](experiments/t4-search.md) | merged (local only) |
| T5 | Does traffic governance protect normal traffic under faults? | [t5-governance.md](experiments/t5-governance.md), [m5-02f-remeasure.md](experiments/m5-02f-remeasure.md) (pending M5-02F merge) | T5 merged; M5-02F fixes pending review |

---

## T1 — Trade concurrency on a unique listing

**Problem.** A second-hand listing is a single unit. Concurrent accepts, unpublish,
payment vs timeout, cancellation and late commands must never produce two active
trades or move money inconsistently (PRD §3.4, INV-01..08).

**Design chosen.** Trade's PostgreSQL row is the only authority
([ADR-002](adr/ADR-002-tradability-authority.md)):
- An accept is a conditional `UPDATE tradable_listings … WHERE status='ELIGIBLE'` in the
  same transaction as the trade insert and its outbox events.
- The partial unique index `one_active_trade_per_listing` is a second line of defence.
- Commands are idempotency-keyed with leases, so a crashed caller's claim is fenced
  ([ADR-006](adr/ADR-006-idempotency.md)).

**Alternatives.** A Redis lock or a Redis Lua pre-reservation with asynchronous order
creation (the PRD's T1-V2) was not adopted; [ADR-003](adr/ADR-003-trade-states.md) would be
revisited if it were. The suite includes an expired Redisson holder that resumes and cannot
steal the reservation, to show that the database, not a lock, arbitrates.

**Evidence (correctness, not throughput).** [m3-06-concurrency.md](testing/m3-06-concurrency.md):
- `OrderedRace` forces each ordering deterministically, using a held authority row and
  observed lock waits. "No sleeps or random repetitions choose the winner."
- The suite covers every PRD §3.4 race, including real Listing HTTP and RocketMQ
  send/consumer-ACK uncertainty.
- Default command: PASS, 137 tests, zero failures/errors/skips, 116.22 seconds.
- `-Pconcurrency-mq`: PASS, 137 tests, zero failures/errors/skips, 138.12 seconds.
- "No production correctness bug was found." The report states its durations are not
  throughput measurements.

**Cost.** Every accept takes a row lock on the authority row and writes trade, offer, outbox
and idempotency rows in one transaction. The suite does not measure that cost.

**Limits.** Crash windows use forced SQL failures and fenced stale callers, not OS/JVM kills.
The V0 path has no Redis/ES reservation, so there is no Lua test.

> **Placeholder — M5-04 T1 round:** 10,000 competing requests, ≥ 2 Trade instances;
> duplicate valid trades, effective throughput, accept latency, lock waits. Not yet measured.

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

**Evidence.** [t2-round1.md](experiments/t2-round1.md): 200 real Trade records per fault, six
faults, 1,200 Trades, 8,400 outbox records and 3,600 Listing projection events.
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

**Cost.** Each Trade produces seven events. Broker recovery included backoff tails (4,831
extra outbox attempts), not just broker boot time. Restart recovery waits for the real
60-second lease.

**Limits (from the report).**
- One recorded local run per fault, in a fixed sequence, with one Listing consumer process.
- No confidence interval, production SLO or universal exactly-once promise.
- Not performed: power loss, broker disk corruption, 16-retry DLQ exhaustion, and the
  100k-event test.
- Consumer-ack is modelled by re-publication, not RocketMQ broker redelivery.
- A longer outage can exhaust ten outbox attempts and require the FAILED-row replay workflow.

> **Placeholder — M5-04 T2 round 2:** larger scale, real broker redelivery, FAILED/DLQ replay.
> Not yet measured.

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
  - The change was reverted (0194feb): **neither shorter bound tested (1 s, 3 s) improved user outcomes; the 30 s default was
    best of the three.**
- **Metaspace (operations).** Locally, Listing reached 91.4–93.6 MiB of the 96 MiB cap, and
  JFR caused Metaspace OOM in 2 of 3 governed environments. In production Listing used
  90.1 MiB after 4 h. Main commit 262c500 raised the cap to 128m.

**M5-02F fixes (pending review; [m5-02f-remeasure.md](experiments/m5-02f-remeasure.md), pending M5-02F merge).**
These lie on the M5-02F branch until it merges. Changes:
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

- T3: no throughput or latency improvement was measured, and E's hit rate (85.9% / 90.6%)
  missed the 95% reference.
- T4: at 10k PostgreSQL was as good as Elasticsearch. Its 1M results are dominated by memory
  limits and generic-plan regressions, not by the engine alone.
- T5: governance hurt publish success under a slow-but-healthy Trade (fixed in M5-02F,
  pending review), and the hot-key caps showed no non-hot benefit.
- T5: the one case-study optimisation (Hikari 1 s) measured worse and was reverted.
