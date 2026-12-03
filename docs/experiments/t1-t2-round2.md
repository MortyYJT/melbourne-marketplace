# T1 benchmark round and T2 round 2: method and results

Status: both formal runs are done (2026-12-03/04). Results are in
[T1 results](#t1-results-formal-run-2026-12-03) and [T2 results](#t2-results-formal-run)
below; raw files are in `results/t1-round1/` and `results/t2-round2/`, and
`scripts/t1-t2-summary.py` recomputes every quantile from them. Method sections
describe what the harness does; where the formal run deviated, the results
sections say so.

Scope: PRD §T1, §T2, the §7.3 experiment rules and the T1/T2 rows of its
experiment table. Prior art reused: the M3-06 invariant oracle
([TradeInvariants](../../marketplace-trade/src/test/java/com/melbournemarketplace/trade/TradeInvariants.java),
[m3-06-concurrency.md](../testing/m3-06-concurrency.md)) and the round-1 T2
topology ([t2-round1.md](t2-round1.md), its publisher worker and audit-trigger
approach). Round 1 used 200 trades per fault (8,400 outbox records), which is
explicitly not PRD scale.

## What is compared, and what is not built

The only reservation path in the code is V0. The accept command locks the
authority row (`SELECT … FOR UPDATE` on `tradable_listings`), then applies a
version-guarded conditional `UPDATE`, with unique constraints and keyed
idempotency receipts.

- **V1 optimistic vs pessimistic: not compared.** There is no optimistic-only
  variant (conditional UPDATE without the row lock, plus retry) in the
  production code, and this step adds none (test sources only). T1 measures V0
  and records the lock waits and DB load that a V1 comparison would need as its
  baseline. Adding V1 would mean changing production code, which needs its own
  task.
- **V2 (Redis Lua pre-reservation, RocketMQ asynchronous ordering): not built.**
  PRD T1 allows V2 only once hot contention demonstrably pressures the database.
  T1 records exactly that evidence: lock-waiter samples, PG CPU from cgroup
  accounting, pg_stat_statements time for the lock statement, rollbacks and
  deadlocks. A V2 proposal should cite those numbers.
- RocketMQ transactional messages are not implemented. The outbox is the only
  delivery mechanism, as PRD T2 allows.

## Common method (§7.3)

- **Opt-in only.** `T1Benchmark` and `T2RoundTwoExperiment` match no
  Surefire/Failsafe naming pattern, so default `./mvnw verify` never runs them.
  The scripts select them with `-Dtest=`. The only default-suite addition is the
  fast `BenchStatsTests`. No pom, production or deploy file changes.
- **CPU isolation.** Containers are pinned to Docker VM CPUs with cpusets and no
  CFS quota. The T4 quota run showed a throttling tail cluster.
  - Pinning: T1 PG `2,3`. T2: trade PG `2,3`, listing PG `4,5`, redis `6`,
    namesrv `7`, broker `8,9`. All are overridable with `-Dt1.pgCpus` /
    `-Dt2.*Cpus`.
  - Accounting: cgroup v2 `cpu.stat` (usage, nr_throttled, throttled_usec) is
    read inside each container at every measured batch or phase boundary.
  - Host processes are not pinned: the Trade, publisher and Listing JVMs and the
    load driver run on the macOS host. They get `-XX:ActiveProcessorCount=2`
    (T1 Trade) and fixed heaps, and their CPU time is recorded per batch/phase.
- **Memory.** Every PostgreSQL container gets 1 GiB and a 256 MiB `/dev/shm`.
  Docker's 64 MiB default failed parallel queries in T4.
- **Contention disclosure.** Each run records host and Docker facts, load
  average, and foreign containers and Java processes (anything outside this
  JVM's own ancestors and children). These are captured at the start and around
  every batch or phase. Runs need an exclusive machine window. A run that
  observes foreign load must be reported as contended or rerun.
- **Load models.**
  - T1 measured batches are open loop: request *i* is due at
    `start + i / rate` whatever earlier responses did. Latency runs from the
    scheduled time, so a slow server cannot hide queueing (no coordinated
    omission). The scheduler's own lag is recorded.
  - T1 setup uses a bounded closed loop (32 in flight). It is not measured.
  - T2 writers are a closed loop (8 threads) through the real Trade beans. T2
    measures publication and consumption, not write latency.
  - Throughput is always split: arrival rate (configured), completed responses
    per second, and *effective* (correct business outcomes) per second over the
    batch makespan.
- **Repetitions.** One discarded T1 warm-up repetition, then at least 3 measured
  repetitions. Each T2 phase is repeated 3 times; the slow outbox-FAILED drill
  runs once (lead decision). It is a timer-driven correctness drill, not a
performance measurement, and the report discloses the single repetition. Reports give the median and range
  across repetitions, not the best run.
- **Statistics.** P50/P90/P95/P99/max use nearest rank over raw samples, with no
  interpolation (`BenchStats`, unit-tested). `scripts/t1-t2-summary.py`
  recomputes every quantile from the committed raw CSVs and fails on any
  mismatch.
- **Local paths.** The committed raw files had the home directory and checkout
  path replaced by `~` and `<repo>` before committing; the foreign-load probe now
  does this at record time.
- **Raw results and reruns.** Per-request and per-event CSVs, per-batch/phase
  JSON, backlog time series, environment and run metadata are written to
  `docs/experiments/results/t1-round1/` and `…/t2-round2/`. PRD §7.3 names a
  `benchmarks/` folder; this task is limited to `docs/`, `scripts/` and test
  sources, so the results stay beside the earlier experiments.

Rerun from the repository root with Docker and JDK 21, in an exclusive window:

```sh
scripts/t1-benchmark.sh -Dt1.rates=1000,R  # 2 instances, 4 x 2,500 requests, warm-up + 3 reps per rate; R from the pilot
scripts/t2-round2.sh                        # defaults: all phases, 3 reps, 100,000-event scale phase
python3 scripts/t1-t2-summary.py            # verify quantiles against raw files, write tables.md
# pilot sizes:
scripts/t1-benchmark.sh -Dt1.reps=1 -Dt1.batch=500 -Dt1.rates=1000,4000 -Dt1.output=target/t1-pilot
scripts/t2-round2.sh -Dt2.reps=1 -Dt2.scaleEvents=35000 -Dt2.faultTrades=200 -Dt2.output=target/t2-pilot \
    -Dt2.phases=scale,crash-before-send,broker-down,lost-send-ack,crash-before-writeback,consumer-crash-before-commit,consumer-crash-after-commit,consumer-retry-dlq,out-of-order,duplicate
```

## T1: competing requests across two Trade instances

Topology: one pinned PostgreSQL 17 (pg_stat_statements, track_commit_timestamp,
`log_lock_waits`) and N=2 real `TradeApplication` JVMs. Each JVM has a 256 MiB
heap, its default Hikari pool of 10 and its own HTTP port; the first instance
applies Flyway. The driver signs RS256 user tokens against a local JWKS that the
instances trust. It publishes listings through Trade's internal eligibility API
and sends every command over real HTTP, round-robin across instances. Hot-key
governance (Sentinel, T5) is off, so it cannot hide contention.

Each repetition fires **10,000 competing requests** in four batches (2,500 each
by default, `-Dt1.batch`). Every request has its own Idempotency-Key unless
stated otherwise:

| Batch | Competition | Expected committed outcome |
| --- | --- | --- |
| single-listing | 2,500 OPEN offers (distinct buyers) on one listing, all accepted at once | exactly 1 Trade; 2,499 `409 LISTING_LOCKED` |
| distributed | 250 listings × 10 offers, accepts interleaved randomly | 1 Trade per listing (250); others `LISTING_LOCKED` |
| duplicate-keys | 250 offers, each accepted 10 times with the same key | 1 Trade per listing; every 201 carries the same trade ID; others `REQUEST_IN_PROGRESS`; one COMPLETED receipt per key |
| pay-cancel | 1,250 RESERVED trades; payment and a buyer- or seller-cancel race on each | CANCELLED; payment 200 ⇔ a payment row exists and exactly one matching refund; otherwise payment `STATE_CONFLICT` |

After the single-listing batch, a sold probe runs. The winner pays, buyer and
seller confirm concurrently (one completion), then 100 late accepts of the
losing offers must all fail (`LISTING_SOLD`).

**Reconciliation:**
- **Per listing:** after every batch, committed rows are checked with the M3-06
  `TradeInvariants` oracle. It covers authority and active trade (INV-01),
  sold-only-once (INV-02), matching identity and state (INV-03), contiguous event
  versions and exact outbox effects (INV-05), and money copied from the offer
  (INV-08).
- **Per batch:** an exact winner count and winner identity (INV-04: the database
  decides one result), receipt replay (INV-05), and no idempotency claim left
  IN_PROGRESS (INV-07).
- **INV-06:** holds by construction. This path has no cache, ES or Redis.
- **Fail conditions:** any 5xx or transport failure fails the run. So does any
  rejection code other than the expected ones. HTTP status codes alone never
  count as correctness.

**Reported per batch and repetition:**
- **Latency:**
  - Acceptance latency: P50/P90/P95/P99/max from the scheduled send, overall,
    per command kind, and for successes and rejections separately.
  - Final trade-creation latency: the trade row's commit timestamp minus the
    scheduled send. Host time is mapped to the DB clock using the median of
    clock probes taken right after each batch; the offset applied is recorded. For synchronous V0 it should be within response-transfer
    time of the 201 latency. It is reported anyway so a V2 asynchronous run
    would be comparable.
  - Clock probes bound the host/DB offset.
- **Throughput:** effective and completed throughput, rejection rate,
  errors/timeouts.
- **Locks:** sampled lock waiters (100 ms, one dedicated connection).
- **DB load:** pg_stat_database deltas (commits, rollbacks, deadlocks, blocks,
  tuples), the top pg_stat_statements entries per batch, PG cgroup CPU and
  throttling, and Trade JVM CPU.

**Arrival rates (lead decision).** The formal run measures two rates per
repetition set: 1,000/s, and a rate R clearly above the completion capacity
observed in the pilot. That way, effective throughput and rejection behaviour
are shown both below and in overload. Each rate gets its own warm-up and three
repetitions, and writes to `rate-<R>/`. If the pilot shows that 1,000/s already
saturates the system, only 1,000/s is run and the report says so.

Limits:
- Two arrival rates, not a full sweep.
- The pay/cancel pair arrives 1 ms apart, so the server, not the driver, decides
  the order. The committed outcome reveals which command won.
- Timeout-vs-payment and accept-vs-unpublish races are not repeated at 10,000
  scale. They stay covered deterministically by M3-06 (`ExpiryTests`,
  `OfferListingRaceIT`).
- The listings are synthetic, and each batch starts from fresh listings in a
  growing database.

## T1 results (formal run, 2026-12-03)

Raw data: [results/t1-round1/](results/t1-round1/) (per-request CSVs, per-repetition
JSON, summary, [tables.md](results/t1-round1/tables.md)). Two Trade JVMs, one pinned
PG (CPUs 2,3, 1 GiB, 256 MiB /dev/shm), 4 × 2,500 competing requests per
repetition, warm-up + 3 repetitions per arrival rate, 239 s in total. No foreign
container was recorded at any batch boundary; the only other JVM was an idle IDE
extension. The host load average at the start was 5.84/4.80/3.48; the 1-minute figure
includes my own sanity run that finished a few minutes earlier. The probe sees
containers and Java processes only. Values are the **median (min–max) of the three repetitions**; latency
is from each request's scheduled send.

**Correctness: every batch of every repetition passed.** Exactly one Trade per
contested listing, with every loser `409 LISTING_LOCKED`; duplicate keys returned
the same trade ID (201 replay) or `REQUEST_IN_PROGRESS`, with one completed
receipt per key; every pay/cancel race ended CANCELLED, with exactly one refund
when payment won; all 100 late accepts after the sale got `LISTING_SOLD`;
TradeInvariants passed on every listing. 0 errors, 0 timeouts, 0 deadlocks,
0 throttled periods, no claim left IN_PROGRESS.

| Rate | Batch | Completed/s | Effective/s | P50 ms | P95 ms | P99 ms | Final-commit P95 ms | Peak lock waiters | PG CPU % |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1,000/s | single-listing | 999.6 (999.6–999.7) | 0.4 | 3.1 (2.8–33.1) | 10.0 (8.4–90.0) | 33.4 (12.1–120.8) | 7.4 | 17 (4–18) | 46 |
| 1,000/s | distributed | 999.5 (996.1–999.7) | 99.9 | 3.2 | 7.9 (7.4–10.9) | 18.2 | 18.2 | 0 | 48 |
| 1,000/s | duplicate-keys | 1,000.0 | 100.0 | 1.6 | 6.5 (6.1–7.9) | 9.6 (9.1–35.8) | 11.7 | 0 | 29 |
| 1,000/s | pay-cancel | 998.0 | 754.9 (738.6–795.6) | 8.1 | 16.4 (12.4–30.6) | 33.9 | — | 3 | 100 |
| 4,000/s | single-listing | 1,183.9 (1,135.8–1,202.1) | 0.5 | 806 | 1,460 (1,431–1,561) | 1,534 | 22.0 | 18 | 64 |
| 4,000/s | distributed | 2,107.3 (1,908.3–2,135.3) | 210.7 | 359 | 630 (611–742) | 781 | 275 | 0 | 118 |
| 4,000/s | duplicate-keys | 3,311.7 (3,061.1–3,382.3) | 331.2 | 124 | 302 (286–359) | 413 | 235 | 1 | 101 |
| 4,000/s | pay-cancel | 1,372.0 (1,320.0–1,385.7) | 1,191.4 | 659 | 1,188 (1,167–1,249) | 1,265 | — | 1 | 152 |

Effective/s counts correct business outcomes only: one reservation per contested
listing, one per duplicate-key offer, and for pay/cancel each completed
cancellation plus each payment that won. Final-commit latency is the winner's
trade-row commit time on the DB clock (offset probed per batch, about −0.3 ms)
minus its scheduled send; for synchronous V0 it is the same order as the 201
latency, so there is no hidden asynchronous gap.

What this shows, within this setup:

- **1,000/s is below capacity for every batch**, including 2,500 accepts on one
  listing: completed throughput equals the arrival rate, and P95 stays under
  about 16 ms (median of repetitions). One repetition of single-listing showed a
  90 ms P95 (P50 33 ms), so the hot-row case has the widest spread.
- **4,000/s is overload.** Completed throughput is bounded at about 1,180/s on one
  hot listing, 2,100/s across 250 listings, 3,300/s for duplicate keys and
  1,370/s for pay/cancel. The open-loop queue grows, P95 reaches 0.3–1.5 s, and
  still nothing fails or is wrongly accepted. These latencies come from a
  2,500-request burst (0.625 s of arrivals at 4,000/s), not from a steady state: they
  show how far a short overload backs up, not a sustained-overload percentile. The
  throughput ceilings (requests over the batch makespan) are unaffected. The
  single-listing ceiling of about 1,180/s also includes the host↔Docker Desktop
  round trip of every lock holder (about 0.3–0.7 ms per probe in these runs), so a
  server in the same network segment as its database will differ.
- **The hot-row limit is lock serialization, not database CPU.** On the single
  listing, PG used about 0.64 of one core while 18 backends waited on the row
  lock, i.e. the two 10-connection pools minus the two holders. Mean time in
  the authority `SELECT … FOR UPDATE` was about 13.5–14 ms at 4,000/s. At
  1,000/s it was 0.6–0.8 ms in two repetitions and 13 ms in the first, the same
  repetition with the 90 ms P95, so the hot row can queue even at 1,000/s.
  Distributed contention showed no lock waiters at all.
- **V2 decision input.** The database is not CPU-saturated at these rates, but
  every loser of a hot listing still queues for the row lock and a pool
  connection before being rejected. A Redis Lua fast-reject (PRD V2) would target
  exactly that queueing. Whether ~1,200 rejected requests/s on one listing is a
  realistic demand is a product question; this run does not justify building V2
  by itself. V1 (optimistic-only) would remove the lock wait but adds retries,
  and it needs a production change to measure.

Limits: one host, with the Trade JVMs and load driver unpinned on macOS (each
Trade JVM used 0.34–1.6 cores per batch); synthetic listings; one Hikari
pool size (10 per instance); two arrival rates, not a sweep. Two earlier formal
runs the same day were discarded: the child Trade JVMs had the test classpath,
and Trade's MyBatis package scan initialized test classes that started stray
Testcontainers inside them. The harness now excludes test classes from child
JVMs.

## T2 round 2: scale and the PRD fault list

Topology is round 1's, reused:
- **Writer:** this JVM runs real business transactions through the Trade service
  beans: publish → offer → accept → pay → cancel. That is 7 outbox events per
  trade, 3 of them ListingTradabilityChanged.
- **Publishers:** two `T2PublisherWorker` JVMs run the production
  OutboxPublisher (`FOR UPDATE SKIP LOCKED`, 60 s lease, backoff, FAILED after
  10 attempts) and RocketOutboxSender.
- **Consumer:** the packaged Listing JVM runs its production push consumer and
  transactional inbox.
- **Broker:** RocketMQ 5.3.2 with the deployed broker configuration on loopback
  ports 39876/33909/33911. These are not OutboxMqIT's ports.

Test-only additions:
- PG audit triggers record every SENT transition, every inbox insert attempt and
  every projection UPDATE in order.
- A listing-keyed trigger can hold or fail a consumer transaction.
- Fault modes wrap the publisher's sender. The production claim, lease and
  backoff are unchanged.

**Scale (lead decision).** The scale phase targets **100,000 business events**,
counted as outbox rows, per PRD T2: 14,286 trades. The consumed projection-event
count is reported alongside. Of those, 42,858 are tradability projection events
that the Listing consumer must process. TradeReserved, TradePaymentSimulated
and TradeCancelled have no consumer in this setup. The expiry checks are
deliberately delivered at their 30-minute due time. All of them must still be
SENT. If the scale phase cannot finish inside the window or the memory caps,
the report states the largest scale reached and why. It must not extrapolate.

| PRD fault | Phase | Injection | Repair / recovery clock start | Phase-specific pass criteria |
| --- | --- | --- | --- | --- |
| Crash after business commit, before send | crash-before-send | Publisher 0 halts (exit 77) when it claims its first tradability event, before calling the broker | Restart publisher 0; the real 60 s lease must expire | Row SENDING with zero consumer deliveries after the crash; later sent and processed once |
| Broker unavailable | broker-down | Broker container stopped before the writes; held for 1 min (`-Dt2.brokerMinutes`) | Restart the same broker and store | Backoff retries counted; nothing lost |
| Send ACK lost | lost-send-ack | Real send succeeds, then the sender throws for 25 events | End of writes | Each of the 25 reaches the consumer at least twice and takes effect once |
| Crash before write-back | crash-before-writeback | Publisher 0 halts after a real send, before SENT | Restart; lease expiry | Row SENDING after the crash; resent with the same ID |
| Consumer crash before its transaction commits | consumer-crash-before-commit | Trigger holds the first listing's projection UPDATE (pg_sleep); Listing is SIGKILLed and the backend terminated | Restart Listing | Held events have no inbox row after the kill; each publisher sent them once, yet they commit after restart: **real broker redelivery** |
| Consumer crash after commit, before ACK/offset | consumer-crash-after-commit | A test trigger slows each projection by 50 ms so pulled messages queue locally. Once a sixth of the phase's projection events committed, pause the broker (pull requests carry the offset commits), wait until ≥20 more commit from the local queue, SIGKILL Listing, unpause | Restart Listing | Redelivered duplicate attempts > 0 (asserted), duplicate effects 0 |
| ACK failure → retry → DLQ | consumer-retry-dlq | Trigger fails 5 listings' consumer transactions; the listener returns RECONSUME_LATER until the broker dead-letters them | Remove the trigger; republish each DLQ message body unchanged | All 15 events reach `%DLQ%listing-tradability-v1` with reconsume counts recorded; replayed IDs equal the originals; processed once |
| Out-of-order | out-of-order | Every reservation snapshot's (v2) first send fails, so production backoff lets the cancellation (v3) overtake it | End of writes | Listings where v3 committed before v2 > 0 (asserted); no projection regression |
| Duplicates | duplicate | After draining, all of the phase's projection events are republished with unchanged IDs and payloads | Replay start (timed separately) | Every event delivered at least twice; duplicate effects 0 |
| Outbox FAILED + replay | outbox-failed-replay | The sender keeps failing 5 listings' v1 snapshots until they reach FAILED through the real backoff (attempt 10, about 8.5–17 min) | Stop the failure; run `marketplace-trade/scripts/replay-outbox.sql` per event in the trade PG container | FAILED visible before replay; event ID and payload unchanged; processed once |

**Common pass criteria, every phase:** within the recovery window (180 s after
the repair action, `-Dt2.recoverySeconds`), all must be zero:
- unsent outbox rows;
- missing or extra processed event IDs (exact set comparison);
- duplicate business side effects (the same listing/version applied twice);
- projection regressions (a lower version applied after a higher one).

In addition, every trade passes `TradeInvariants`, and the Listing projection
equals the Trade authority (AVAILABLE, version 3) for every listing.

**Reported per phase and repetition:**
- **Backlog:** peak unsent and peak unprocessed, sampled every 1 s and stored as
  a time series.
- **Recovery:** repair-to-drained time.
- **Retries and duplicates:** outbox retries (attempts − 1) and duplicate
  delivery attempts seen by the consumer.
- **Publish throughput:** SENT rows per second over the publish span, plus the
  peak second.
- **End-to-end latency:** outbox `occurred_at` → first successful consumer
  commit (pg_xact_commit_timestamp). Both databases share the Docker VM clock.
- **Evidence and resources:** phase-specific evidence (above), cgroup cpu.stat
  per container, and child JVM CPU.

Deviations and caveats to keep in the report:

- **Broker retry delays are shortened** for the whole run: `messageDelayLevel`
  is 1 s × 18 in a test-only broker config, so the consumer's fixed default of
  16 reconsumes reaches the DLQ in tens of seconds instead of hours. Whether
  RocketMQ 5.3.2 with `timerWheelEnable=true` applies this ladder: in the pilot,
  all 15 failing events reached the DLQ in 97 s with a recorded reconsume count of
  17, and were replayed once. Round 1 never reached the DLQ.
- **Publisher polling.** The publisher polls every 25 ms (`-Dt2.pollMs`), as in
  round 1. The production default `marketplace.mq.poll-ms=1000` with batches of
  10 caps one instance at about 10 events/s. A 100,000-event backlog would then
  take about 2.8 h per instance. The publish-throughput figure is therefore
  conditional on the poll interval, and the report must say so.
- **Instrumentation overhead.** Test triggers add writes to every SENT
  transition, inbox insert and projection update. Test-only indexes on
  `outbox(occurred_at)` and `inbox(received_at)` also add work to every insert;
  they keep the 1 s time-scoped samples from scanning the whole outbox. The figures are experiment
  measurements, not production capacity.
- **DLQ replay.** Replay republishes the DLQ message body with its original key.
  The documented outbox replay SQL covers only FAILED rows; a SENT row that
  dead-lettered at the consumer has no production replay tool yet, which is a
  finding in itself.
- **Recovery clocks differ:** repair action for outages and crashes, end of
  writes for ACK loss and reordering, replay start for duplicates. They are
  not comparable SLAs.
- **Single-threaded consumer.** The Listing consumer is configured with
  `consumeThreadMin=1`/`Max=2` and an unbounded queue, so effectively one
  thread consumes. In the pilot it processed about 190 events/s while two
  publishers sent about 450 events/s (round 1 had suggested 60–85/s). Consuming 42,858 projection
  events therefore takes minutes, and the scale phase's end-to-end latency
  mostly measures that queue. The scale phase drains within its own bound
  (`-Dt2.scaleWindowSeconds`, default 1,800 s); fault phases keep the 180 s
  window. The publish rate and consume rate are reported separately.
- **Expiry messages.** Every trade also publishes an expiry check due 30
  minutes later. Earlier phases' checks therefore fall due during later phases.
  They have no consumer here, but the broker's timer delivery work lands on its
  pinned CPUs, which per-phase broker cpu.stat records.
- **Failure semantics.** A failed phase writes its JSON with `status: failed`,
  the reason and the evidence so far, then ends the run. Later phases are scoped
  by start time and assume a drained system. A DLQ phase that times out is
  therefore reported as "not exercised", and the remaining phases are rerun with
  `-Dt2.phases=` excluding it. T1 likewise writes a failed repetition's partial
  result, and its raw requests, before stopping.
- **Not covered:** broker disk loss, power loss, PG failover, multiple consumer
  instances, or long outages beyond the backoff ladder (except the FAILED
  drill).

## T2 results (formal run)

Raw data: [results/t2-round2/](results/t2-round2/) (per-event latency CSVs, backlog
time series, per-phase JSON with reconciliation, cgroup and child-JVM CPU, evidence
and foreign-load records; [tables.md](results/t2-round2/tables.md)). Sizes are as
planned: the scale phase writes **100,002 outbox rows** (14,286 trades × 7 events)
of which **42,858** are tradability projection events that the Listing consumer
must process; each fault phase uses 1,000 trades (7,000 outbox rows, 3,000
projection events). Three repetitions of every phase; the FAILED drill ran once
(lead decision, below). Values are the **median (min–max) of the repetitions**.
End-to-end latency is outbox `occurred_at` → first successful consumer commit.

**Correctness: all 31 phase runs passed.** In every run, within its recovery
window, all of these were zero: unsent outbox rows, missing and extra processed
event IDs (exact set comparison), duplicate business side effects (same
listing/version applied twice), projection regressions (a lower version applied
after a higher one) and FAILED rows left over. TradeInvariants passed on every
trade, and every Listing projection equals the Trade authority (AVAILABLE, v3).

**Load caveat.** The host load average recorded at each invocation's start was
2.46/2.36/2.74 (invocation 1, repetition 1), **10.47/9.58/8.41** (invocation 2,
repetition 2, started at 22:28, about ten minutes after invocation 1 was killed),
3.56/3.26/3.51 (invocation 3, repetition 3) and 3.31/3.90/3.92 (the FAILED drill).
Whatever produced the high load before invocation 2 is unknown (the foreign-load
probe sees only containers and Java processes, and it recorded none). Repetition 2
and, less so, repetition 1 ran slower than repetition 3 in the harness's own
bookkeeping: fault-phase seeding took 7.4–12.5 s (rep 2) and 3.7–10.0 s (rep 1)
against 3.3–3.7 s (rep 3), and invariant checks 35–65 s (rep 2) and 12–70 s (rep 1)
against 11–26 s (rep 3). **Treat repetition 2's scale-phase performance (publish
rate 336/s, seed 132 s, end-to-end latency bounds) as possibly contended**; the
medians and ranges below include it. Correctness is unaffected: every phase of
every repetition reconciled to zero.

| Phase | Reps | Outbox rows | Consumed | Repair→drained s | Peak unsent | Peak unprocessed | Outbox retries | Duplicate deliveries | Publish/s | E2E P50 s | E2E P95 s | Reordered listings |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| scale | 3 | 100,002 | 42,858 | 166 (154–167) | 82,694 (65,265–83,314) | 35,437 (27,972–35,704) | 0 | 0 | 444 (336–484) | 96.9 (90.1–103.4) | 159.2 (147.2–161.2) | 0 |
| crash-before-send | 3 | 7,000 | 3,000 | 56 (50–57) | 6,068 (5,735–6,275) | 2,602 (2,462–2,690) | 8 (3–10) | 0 | 117 | 8.6 (8.3–13.9) | 13.4 (12.9–18.4) | 3 (0–10) |
| crash-before-writeback | 3 | 7,000 | 3,000 | 56 (53–57) | 6,122 (5,925–6,216) | 2,626 (2,539–2,662) | 8 (6–8) | 1 | 117 | 10.5 (8.5–12.0) | 16.0 (13.5–16.7) | 1 (0–4) |
| broker-down | 3 | 7,000 | 3,000 | 43 (23–44) | 7,000 | 3,000 | 31,948 (20,417–34,360) | 0 | 223 (221–360) | 83.6 (69.8–86.3) | 96.0 (81.1–96.4) | 499 (465–506) |
| lost-send-ack | 3 | 7,000 | 3,000 | 14 (12–16) | 4,792 (4,667–5,498) | 2,049 (1,997–2,341) | 25 | 25 | 303 (278–457) | 8.8 (6.4–9.3) | 13.3 (11.4–15.1) | 0 |
| consumer-crash-before-commit | 3 | 7,000 | 3,000 | 19 (12–22) | 4,842 (4,744–5,432) | 2,999 (2,995–3,000) | 0 | 0 | 315 (301–462) | 18.6 (9.1–22.0) | 18.8 (11.4–22.6) | 0 |
| consumer-crash-after-commit | 3 | 7,000 | 3,000 | 17 (8–24) | 4,846 (4,697–5,412) | 2,848 (2,830–2,928) | 0 | 12 (10–18) | 334 (330–471) | 37.1 (33.5–43.0) | 37.6 (33.6–44.2) | 0 |
| consumer-retry-dlq | 3 | 7,000 | 3,000 | 1 | 4,971 (4,451–5,492) | 2,140 (1,928–2,367) | 0 | 0 | 349 (279–460) | 7.8 (6.4–8.4) | 12.0 (11.3–12.5) | 3 (1–3) |
| out-of-order | 3 | 7,000 | 3,000 | 15 (14–17) | 5,038 (4,929–5,640) | 2,317 (2,278–2,544) | 1,000 | 0 | 309 (281–411) | 9.8 (8.8–11.3) | 17.9 (14.6–19.6) | 1,000 |
| duplicate | 3 | 7,000 | 3,000 | 13 (12–14) | 4,792 (4,572–5,429) | 2,053 (1,956–2,323) | 0 | 3,000 | 322 (318–471) | 7.7 (6.2–7.9) | 11.8 (11.0–12.7) | 0 |
| outbox-failed-replay | 1 | 7,000 | 3,000 | 1 | 5,352 | 2,297 | — | 0 | 8 | 6.8 | 11.5 | 0 |

Repair→drained is the time from the repair action (or, for the finite injections,
the end of writes) until unsent and unprocessed both reached zero. "Peak" values
are 1 s samples of rows not yet SENT, or not yet processed by the consumer; unsent
counts also include lifecycle and expiry rows that no consumer reads. Outbox
retries are attempts − 1 summed over the phase's rows (the replay SQL resets
attempts, so the drill's count is not meaningful). Publish/s is SENT rows divided
by the span between the first and last SENT; it is conditional on the 25 ms poll
interval and two publishers (the production default of a 1 s poll with batches of
10 caps one instance at about 10 events/s). Reordered listings are listings where
the v3 snapshot committed in the consumer before v2. It is also non-zero in
phases where a retry or resend delays one snapshot (broker-down, crashes, DLQ),
and none of these reorderings caused a regression.

What each phase showed:

- **Scale (100,002 events, no limit hit).** Publishing held 336–484 events/s;
  the single-threaded Listing consumer was the bottleneck: 42,858 events took
  3.5–5 minutes end to end (about 140–210 events/s, derived from seed + drain
  time: 226, 299 and 207 s), so up to 35k projection events were queued at once and
  end-to-end P95 was 147–161 s. That latency is consumer queueing, not publish
  delay. The trade PG used 1.1–1.5 of its two pinned CPUs, the Listing PG 3–5%, the
  broker 12–22%, with no CPU throttling anywhere; the consumer JVM used 26–56
  CPU-seconds and each publisher 16–34. One repetition was slower (rep 2: 336
  events/s, seed 132 s versus 53–60 s, invariant check 466 s versus 157–189 s);
  no foreign load was recorded and the cause is unknown, which is why the spread
  is reported.
- **Crash after commit, before send / before write-back.** The killed publisher
  left its leased batch SENDING; the second publisher could not claim it, so
  recovery waited for the real 60 s lease (repair→drained 50–57 s after the
  restart). The affected events waited about 60 s end to end (max 60.0–60.1 s),
  above P99. Before-send: 0 consumer deliveries until the resend, then exactly
  one. Before-write-back: the already-sent event was redelivered with the same
  ID (1 duplicate delivery), applied once.
- **Broker down.** A 60 s outage caused 20k–34k backoff retries across the 7,000
  rows (exponential, 1–2 s base). After the broker restarted, everything drained
  in 23–44 s; end-to-end P95 81–96 s (max 82–101 s). Nothing was lost or
  duplicated.
- **Lost send ACK.** 25 events were sent successfully and then reported as failed:
  all 25 were redelivered with the same IDs (25 duplicate deliveries) and applied
  once.
- **Consumer crash before commit (real broker redelivery).** A trigger held the
  first listing's projection transaction; the consumer was SIGKILLed and the
  backend terminated. All 3 held events had no inbox row after the kill, each had
  been published exactly once, and all 3 were committed after restart:
  redelivery by the broker, not a resend.
- **Consumer crash after commit, before ACK/offset.** With the broker paused so
  that offsets could not be reported, the consumer committed 21 more events
  locally before SIGKILL. After restart, 10–18 events were delivered again and
  skipped by the inbox; duplicate effects 0.
- **ACK failure → retries → DLQ → replay.** Five listings' projection
  transactions failed. All 15 of their events reached the dead-letter topic
  `%DLQ%listing-tradability-v1` in 70–94 s (reconsume count 17), because the
  test broker uses a 1 s retry ladder instead of the default one; production
  would take hours. Their bodies were republished with unchanged event IDs and
  each was applied once. There is no production tool for this step (the outbox
  replay SQL only handles rows that never reached SENT); the harness
  republishes the DLQ message itself.
- **Out of order.** Each repetition forced 1,000/1,000 listings' v2 snapshot to fail
  its first send, so the cancellation (v3) overtook the reservation (v2). The
  consumer applied v3 first and skipped v2: 0 regressions, 0 duplicate effects.
- **Duplicates.** All 3,000 projection events were republished with unchanged IDs
  (replay took 5.6, 5.8 and 1.5 s): 3,000 duplicate deliveries, 0 effects.
- **Outbox FAILED and replay (once).** Five v1 snapshots kept failing until they
  reached FAILED through the production backoff after 821 s (13.7 min, attempt
  10; nothing accelerated in SQL). `marketplace-trade/scripts/replay-outbox.sql`
  then requeued each one with its event ID and payload unchanged (checked
  byte-for-byte), and all were applied once within 1.2 s. As agreed, this is a
  timer-driven correctness drill with a single repetition, not a performance
  measurement.

### Attempts that were invalid or interrupted

The committed results come from four invocations whose files are numbered 1–4:
1 = repetition 1 (all ten phases), 2 = repetition 2, 3 = repetition 3 (final) and
4 = the FAILED drill. Counting every start there were five. Invocation 2 also contained
repetition 3's first attempt (no data from it is kept), and a fifth,
uncommitted invocation held repetition 3's second attempt. Each started from empty
databases. The record of what did not count:

1. **Earlier T1 runs (two) and the T2 pilot were contaminated by my own harness.**
   The child Trade/publisher JVMs ran on the full test classpath, and Trade's
   MyBatis package scan initialized every test class, which started stray
   Testcontainers inside them. T1 was rerun after excluding `test-classes` from
   child classpaths; only the clean rerun is committed. The same scan also ran my
   T2 harness's static container block inside ordinary default-`verify` test JVMs
   until review caught it; the root fix narrowed `mybatis-plus.type-handlers-package`
   in trade, listing and user to a dedicated `.mybatis` handler package, and tests now
   guard both the handler registration and the absence of experiment containers.
2. **Invocation 1 was killed during repetition 1's FAILED drill** when the agent
   session was replaced (22:18). Repetition 1's ten phases had completed and are
   kept; the drill was run later in invocation 4.
3. **Repetition 3, attempt 1 (interrupted at 23:29).** In invocation 2 the scale phase of repetition 3 spent more than
   25 minutes in the post-phase TradeInvariants reconciliation. The outbox held
   263k rows by then, and the checker's per-trade query on `outbox(aggregate_id)` is
   unindexed, so each of 14,286 checks scanned the whole table while the trade PG
   sat at 200% CPU. It would have needed about another hour. I stopped it.
4. **Repetition 3, attempt 2 (stopped at 00:02).** The `pkill` I used to stop attempt 1
   missed the Listing consumer of invocation 2: its command line has a relative jar path. It
   stayed alive in the same consumer group, pointing at a database that no longer
   existed, and held the topic's single queue while failing every message, so the
   new scale phase could never drain. Repetitions 1 and 2 were unaffected (no
   leftover process existed before them). `scripts/t2-round2.sh` now refuses to
   start while a Listing consumer or publisher worker is alive.
5. **Repetition 3 final (invocation 3, 02:11–02:29, 1,090 s) and the FAILED drill
   (invocation 4, 02:29–02:44, 873 s)** ran on a verified-clean machine.

### Reconciliation scan cost

TradeInvariants runs after every phase and, for the same oracle that checked the
race suite, queries the outbox per trade with no index on `aggregate_id`. That cost
was measured but is not part of any latency: invariant time was 1–70 s per fault
phase and 157–466 s for scale, and it grows with every row left in the database
(attempt 1 above shows the extreme), so a fresh database per repetition is the safe
default.
The harness now creates a test-only `outbox(aggregate_id)` index for future runs
(`T2Ledger.install`, test sources only; no production migration). A sanity run of
the `duplicate` phase with it recorded the index in `environment.json`
(`testOnlyIndexes`), reconciled to zero, and took 0.5 s for the invariant check
against 26–67 s without it. The committed results were produced without the index,
so they include none of its write overhead.

### Footprint and limits

Each invocation also ran one idle unlabeled `postgres:17` container (0.04–0.5% CPU),
created at the start of the invocation by Spring's MyBatis package scan initializing
TradeInfrastructureTest's static container inside the harness JVM itself (the same
mechanism that contaminated the child JVMs, since removed by narrowing the scan); it is
recorded as a foreign container in the phase records. The only other Java process
was an idle IDE extension. Containers were pinned to cpusets with no CFS quota (trade
PG 2,3; Listing PG 4,5; Redis 6; NameServer 7; broker 8,9), and no throttled period
was recorded. Limits: one local host with host-run JVMs; one queue per topic and
one consumer process with a single effective thread; the test-only audit triggers
add writes to every send, inbox insert and projection update; the broker retry
ladder is shortened; consumer CPU, publish rate and queueing are specific to the
25 ms poll and two publishers; no power loss, broker disk loss, PG failover,
multiple consumers or outages longer than the backoff ladder (except the FAILED
drill) were tested.

## Pilot findings and runtime estimate

> **Superseded and partly contaminated.** The pilot (and two later T1 runs) ran with
> stray test containers inside the child JVMs (see "Attempts that were invalid").
> Its figures were used only to size the formal runs; do not cite them. In particular
> the statement below that 1,000/s is already above capacity for the hot-row
> batches is **wrong**: in the clean formal run, 1,000/s kept up in every batch
> (completed throughput ≈ arrival rate) and the hot-row ceiling is about 1,180/s.

The pilot ran T1 with 500-request batches at 1,000/s and 4,000/s (warm-up plus
one repetition each). It ran T2 with a 35,000-event scale phase and nine fault
phases at 200 trades, one repetition each, excluding the FAILED drill. Every
correctness check passed. Two harness defects were found and fixed:

- **Child-JVM CPU read 0 on macOS** (ProcessHandle cannot see other processes'
  CPU time). It now falls back to `ps`.
- **consumer-crash-after-commit timed out.** The consumer had caught up, so with
  the broker paused it had nothing queued to commit. It now uses a test-only
  50 ms per-projection delay during that phase; the rerun saw 20 commits while
  paused and 13 redelivered duplicate attempts.

What the pilot showed (indicative only; the formal runs replace these):
- **T1 capacity.** Completed throughput was about 730–850/s for single-listing
  and pay/cancel, about 1,000–1,600/s for distributed, and about 2,300/s for
  duplicate keys. (Contaminated: it suggested that 1,000/s was above capacity for
  the two hot-row batches; the formal run disproved that.) 4,000/s was clearly above
  capacity everywhere. PG used 0.5–1 of its 2 pinned CPUs, with up to 18 sampled lock
  waiters.
- **T2.** Publishing ran at about 450 events/s with two publishers and a 25 ms
  poll. The consumer ran at about 190/s. Scale-phase end-to-end P95 was about
  56 s, which is consumer queueing. Lease-bound crash phases take about 60 s and
  broker-down about 125 s; the DLQ took 97 s.

| Suite | Basis | Estimate |
| --- | --- | --- |
| T1 formal | pilot run took 41 s for both rates at 1/5 batch size and one repetition; formal is 5× batches, warm-up + 3 repetitions per rate | **about 6–8 min** |
| T2 scale, per repetition | pilot 35k events: writes 20 s, drain 59 s after writes, invariants 16 s → 100k ≈ 3× | about 5 min |
| T2 nine faults, per repetition | pilot about 6.5 min at 200 trades, mostly fixed lease/outage/DLQ waits; 1,000 trades adds consumer time | about 8 min |
| T2 FAILED drill, once | real backoff to attempt 10 | 10–18 min |
| **T2 total** | 3 × (scale + faults) + FAILED + start-up | **about 55–60 min** |

Actual formal run times: T1 239 s for both rates (the committed run). T2 was
four invocations: repetition 1 about 23 min before it was interrupted, repetition
2 about 33 min, repetition 3 18 min and the FAILED drill 14.5 min; the aborted
attempts above cost roughly two further hours. The estimate for a clean T2 (about
55–60 min) held for the final invocations.

Suggested windows: T1 formal (~8 min), then T2 in one window (~60 min) or split
into scale + faults (~40 min) and the FAILED drill (~20 min).

## Decisions recorded

1. **Event count:** 100,000 counts outbox rows; the consumed projection-event
   count is reported beside it.
2. **FAILED drill:** one repetition, disclosed as a correctness drill.
3. **T1 arrival rates:** two rates, 1,000/s and one above the pilot's observed
   completion capacity, unless 1,000/s already saturates.
