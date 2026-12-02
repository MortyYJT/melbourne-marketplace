# T2 round 1: local fault experiments

## Scope and environment

Run on 2026-12-02, Apple Silicon/aarch64, macOS 26.7.3, JDK 21.0.13.1,
Docker Desktop engine 29.6.1 with 8,321,515,520 VM bytes, PostgreSQL 17.12,
Redis 7.4 and RocketMQ 5.3.2. The pinned broker config enables its timer wheel;
NameServer heap is 48 MiB and broker heap 128 MiB. Child Java heaps are 160 MiB.
The JVM reported 10 processors. See the machine-generated
[environment](results/t2-round1/environment.txt) and [CSV](results/t2-round1/measurements.csv).

This run uses **200 real Trade records with simulated payment/cancellation per fault**, six faults:
1,200 Trades, 8,400 total outbox records and 3,600 Listing projection events.
Each Trade produces seven events, including three authority snapshots. This is
not the PRD's 100,000-event T2 acceptance or 10,000-request T1 workload.

Primary reconciliation is the live Listing projection path. Lifecycle messages
have no implemented consumer; expiry triggers have a future 30-minute deadline
and their Trades are already cancelled. They must be SENT, but are not counted
as unprocessed consumer work in this observation window. Real timer consumption
is separately covered by M3-05/M3-06. No global zero-backlog claim includes future
scheduled messages or topics without a consumer.

## Method

The opt-in harness uses real Trade service beans/transactions to publish, submit,
accept, pay and cancel. An independent headless Trade JVM runs the production
OutboxPublisher and RocketOutboxSender, looping every 25 ms (batch size remains ten).
A packaged Listing process runs its production consumer. PG and broker data survive
process/container restarts within a case. Isolated Testcontainers are destroyed at
exit. No production Java implementation is changed for these experiments.

Listing's PG enables track_commit_timestamp. Event latency is outbox occurred_at
to pg_xact_commit_timestamp(inbox.xmin), i.e. first successful consumer transaction
commit, not merely receipt/ACK. Both PG containers use the same Docker host clock.
A 100-ms sampler observes unprocessed projection IDs and unsent outbox rows; these
are sampled peaks, not continuous queue-depth maxima. It never substitutes broker
message counts for business reconciliation. Measurement queries and test-only
triggers add overhead; these are not production throughput benchmarks.

Test-only Listing triggers record every committed inbox INSERT attempt (including
ON CONFLICT duplicates) and every listings UPDATE, including same-version updates (v -> v). Duplicate
side effects means repeated UPDATEs of the same listing/version, without a unique
constraint hiding that evidence. Final projection is checked against authority;
TradeInvariants also reconciles all 200 Trades' occupation, money/audits and exact
event effects after each phase. Three final snapshots per listing may arrive out
of order; older versions being skipped is correct, not a lost business update.

Faults:

- **broker-down:** confirmed stop, continue Trades, hold for N=1 minute, restart the
  same broker/store. The recovery clock starts at the restart action.
- **consumer-down:** stop the Listing process, continue Trades, wait until all
  outbox records are SENT, then restart Listing with its original DB/consumer group.
- **duplicate:** after initial catch-up, resend every one of the 600 projection
  event IDs/payloads through the real broker. Wait for a second committed delivery
  attempt for every ID, not just a flat inbox count.
- **producer-ack:** after 25 real successful authority sends, inject exceptions
  before SENT. Retry uses the original IDs; each is observed at least twice.
- **consumer-ack:** re-publication of 25 committed event IDs (models the inbox
  effect of a lost consumer ACK; not RocketMQ broker redelivery). The duplicate
  and consumer-ack phases share re-publication through a separate producer and
  differ only in count (600 vs 25). No consumer JVM-halt test is performed.
- **trade-restart:** halt the separate publisher Trade JVM with exit 77 immediately
  after a real authority send and before SENT. Assert the row remains SENDING,
  restart against the same DB and allow its real 60-second lease to expire. The
  business-write JVM remains alive; this is a publisher-instance restart, not loss
  of PostgreSQL or the entire application fleet.

Recovery window is 180 seconds after the repair action, including process startup
and lease waiting. Duplicate/consumer-ACK phases time their post-commit re-publication
window separately. Latency still describes initial business processing, not the
second delivery. CSV pre_recovery_seconds is setup/generation before the repair
clock; it is not an outage duration for duplicate/ACK cases. retries is the sum of
outbox attempts minus one, not the broker consumer's retry counter.

## Results

Formal rerun: PASS, six cases in **478 seconds** including setup and
upstream regressions. [run.txt](results/t2-round1/run.txt) records the actual UTC
start/end, elapsed wall seconds and exit code. All six reconciled within their
180-second recovery windows, with the measured residuals shown below. All 1,200
Trades also passed the DB invariant checker.

| Fault | Peak unprocessed projection IDs | Peak unsent outbox | Recovery s | Extra outbox attempts | Unprocessed / unsent / duplicate effects |
| --- | ---: | ---: | ---: | ---: | --- |
| broker-down | 600 | 1400 | 34.687 | 4831 | 0 / 0 / 0 |
| consumer-down | 600 | 589 | 16.505 | 0 | 0 / 0 / 0 |
| duplicate | 223 | 522 | 9.443 | 0 | 0 / 0 / 0 |
| producer-ack | 243 | 561 | 7.171 | 25 | 0 / 0 / 0 |
| consumer-ack | 248 | 580 | 0.560 | 0 | 0 / 0 / 0 |
| trade-restart | 599 | 1400 | 51.082 | 5 | 0 / 0 / 0 |

First successful consumer-commit latency:

| Fault | P50 ms | P95 ms | P99 ms | Max ms |
| --- | ---: | ---: | ---: | ---: |
| broker-down | 64146.538 | 81196.571 | 89380.665 | 93548.979 |
| consumer-down | 27371.591 | 30817.636 | 31607.418 | 31879.469 |
| duplicate | 2988.798 | 6931.311 | 7212.736 | 7370.669 |
| producer-ack | 3470.471 | 6271.020 | 6554.046 | 6635.047 |
| consumer-ack | 3703.342 | 6805.997 | 7213.645 | 7236.390 |
| trade-restart | 23695.536 | 27683.140 | 27971.907 | 60084.484 |

The broker was confirmed stopped for at least one minute; the interval before the
restart action was 60.664 s. The Listing-stop-to-restart-action interval
was 18.747 s. Restart retained the real lease: 5 outbox rows needed a
second claim and recovery took 51.082 s. No next_attempt_at or lease_until
was accelerated in SQL.

Producer ACK injection selected 25 real successful sends; each ID was received at
least twice. Duplicate is re-publication of all 600 projection IDs; consumer-ack is
re-publication of 25 committed event IDs (models the inbox effect of a lost consumer
ACK; not RocketMQ broker redelivery). Both phases share this separate-producer
mechanism and differ only in count. Per-ID delivery audits confirmed those repeats.

Every listings UPDATE is audited, including v -> v. No other listing UPDATEs occur
in this harness. Repeated (id, NEW.tradability_version) counts therefore detect even
the same snapshot being applied twice consecutively. T2AuditTests deliberately
performs v->1 then 1->1 and observes two audit rows / one duplicate effect; it fails
with the old conditional trigger. The experiment rows above report actual measured
unprocessed(), unsent() and duplicateEffects() values, not literal CSV zeros.

Recovery clocks are explicit: repair action for broker/consumer/Trade outages, end
of generation for finite producer-ACK injection, replay start for duplicate/consumer-
ACK cases. They are not directly comparable production SLAs. Restart P99 was
27.972 s while its maximum was 60.084 s; percentiles alone cannot establish zero
missing work. Broker recovery included backoff tails (4,831 extra outbox attempts),
not just broker boot time. Latency does not include later re-publication completion.

The normal regression gate passed **138 tests**, zero failures/errors/skips, in
**208 seconds**. Its UTC timestamps, exit code and module test counts are in
[regression-run.txt](results/t2-round1/regression-run.txt). The experiment profile
runs upstream common/Listing tests and one Trade IT containing all six cases; it
intentionally skips Trade Surefire. Only this stricter-audit rerun is reported here.


## Reproduce

JDK 21, Docker and free loopback ports 39876/33909/33911 are required. No host
stack is modified. The opt-in profile skips Trade's Surefire tests and selects only this Trade IT;
upstream common/Listing regression tests still run. Ordinary verify retains the
normal Trade tests/ITs and excludes this long harness.

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
marketplace-trade/scripts/t2-round1.sh
# Same profile, optional scale/duration:
marketplace-trade/scripts/t2-round1.sh -Dt2.trades=200 -Dt2.broker-minutes=1
# Ordinary regression gate:
./mvnw -q -pl marketplace-trade,marketplace-listing -am verify
```

The script writes run.txt with actual UTC start/end, elapsed wall seconds and exit
code. It overwrites versioned result CSV/environment files; review the diff
before committing a rerun. Child logs/phase markers are in Trade's target/t2-round1.
There was no BENCHMARK_PLAN.md in this base revision; method and assertions follow
PRD T2, its experiment table, ADR-008 and the M3-06 race inventory.

## Limits and next steps

One recorded local run per fault, in a fixed sequence with warm contexts differing
between phases; uniform listings, one queue per topic and one Listing
consumer process; no confidence interval, multi-host clock study, production SLO
or universal exactly-once promise. Recovery depends on durable PG/broker storage,
retention, retry caps and repair within the stated window. A longer outage can
exhaust ten outbox attempts and require the existing FAILED-row replay workflow.
No power loss, broker disk corruption, 16-retry DLQ exhaustion or 100k-event test
was performed. Next rounds should vary load/outage duration, record broker-native
lag alongside the business metric and deliberately exercise FAILED/DLQ replay.
