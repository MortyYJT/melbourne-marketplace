# T1 benchmark round and T2 round 2: method (draft, no results yet)

Status: the harnesses, scripts and this method are ready, and a reduced-size
pilot has run (2026-12-03, exclusive window; results under `target/`, not
committed). **No formal run has been made.** Durations below come from the
pilot and are scheduling estimates, not reported measurements. Results, tables and conclusions will be added after the formal
runs; nothing here may be quoted as a performance figure.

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

## Pilot findings and runtime estimate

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
  duplicate keys. 1,000/s is already above capacity for the two hot-row batches
  but not for the others, so both rates stay. 4,000/s is clearly above capacity
  everywhere. PG used 0.5–1 of its 2 pinned CPUs, with up to 18 sampled lock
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

Suggested windows: T1 formal (~8 min), then T2 in one window (~60 min) or split
into scale + faults (~40 min) and the FAILED drill (~20 min).

## Decisions recorded

1. **Event count:** 100,000 counts outbox rows; the consumed projection-event
   count is reported beside it.
2. **FAILED drill:** one repetition, disclosed as a correctness drill.
3. **T1 arrival rates:** two rates, 1,000/s and one above the pilot's observed
   completion capacity, unless 1,000/s already saturates.
