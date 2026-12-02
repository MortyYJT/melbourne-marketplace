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
ON CONFLICT duplicates) and every actual tradability-version UPDATE. Duplicate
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
- **consumer-ack:** model ACK loss after commit by broker redelivery of 25 already
  committed IDs. This reuses M3-06's post-commit boundary injection; it does not drop
  TCP ACK packets or alter the production listener.
- **trade-restart:** halt the separate publisher Trade JVM with exit 77 immediately
  after a real authority send and before SENT. Assert the row remains SENDING,
  restart against the same DB and allow its real 60-second lease to expire. The
  business-write JVM remains alive; this is a publisher-instance restart, not loss
  of PostgreSQL or the entire application fleet.

Recovery window is 180 seconds after the repair action, including process startup
and lease waiting. Duplicate/consumer-ACK phases time their post-commit redelivery
window separately. Latency still describes initial business processing, not the
second delivery. CSV pre_recovery_seconds is setup/generation before the repair
clock; it is not an outage duration for duplicate/ACK cases. retries is the sum of
outbox attempts minus one, not the broker consumer's retry counter.

## Results

Formal run: PASS, six cases in **342.08 seconds** including setup and upstream
regressions. All six reconciled within their 180-second recovery windows:
unprocessed projection events = 0, unsent outbox records = 0, duplicate projection
side effects = 0. All 1,200 Trades also passed the DB invariant checker.

| Fault | Peak unprocessed projection IDs | Peak unsent outbox | Recovery s | Extra outbox attempts | Remaining / duplicate effects |
| --- | ---: | ---: | ---: | ---: | --- |
| broker-down | 600 | 1400 | 74.041 | 8380 | 0 / 0 |
| consumer-down | 600 | 15 | 9.748 | 0 | 0 / 0 |
| duplicate | 94 | 219 | 3.357 | 0 | 0 / 0 |
| producer-ack | 289 | 687 | 2.812 | 25 | 0 / 0 |
| consumer-ack | 282 | 660 | 0.181 | 0 | 0 / 0 |
| trade-restart | 599 | 1400 | 57.659 | 8 | 0 / 0 |

First successful consumer-commit latency:

| Fault | P50 ms | P95 ms | P99 ms | Max ms |
| --- | ---: | ---: | ---: | ---: |
| broker-down | 104352.651 | 121589.821 | 126071.620 | 128900.116 |
| consumer-down | 12497.033 | 15348.787 | 15648.134 | 15759.860 |
| duplicate | 792.061 | 1137.569 | 1174.363 | 1194.419 |
| producer-ack | 1349.839 | 2427.074 | 2509.778 | 2532.175 |
| consumer-ack | 1265.191 | 2300.600 | 2392.341 | 2421.426 |
| trade-restart | 7892.098 | 9050.015 | 9144.311 | 60100.905 |

The broker was confirmed stopped for at least one minute; the measured interval
before the restart action was 60.618 s. The Listing-stop-to-restart-action interval
was 7.955 s (generation plus waiting for publication). Restart retained the real
lease: eight outbox rows needed a second claim, and recovery took 57.659 s after
the repair action. No next_attempt_at or lease_until was accelerated in SQL.

Producer ACK injection selected 25 real successful sends; each ID was received at
least twice. Duplicate delivery replayed all 600 projection IDs; consumer-ACK loss
replayed 25 committed IDs through the broker. Per-ID delivery audits confirmed
those repeats; repeated projection-version UPDATEs stayed zero.

Recovery clocks are intentionally explicit: repair action for broker/consumer/
Trade outages, end of workload generation for the finite producer-ACK injection,
and replay start for duplicate/consumer-ACK cases. They are not directly comparable
production SLAs. The restart's P99 was only 9.144 s while its maximum was 60.101 s:
a small lease-held tail is why percentiles alone cannot establish zero missing work.
Broker recovery included exponential-backoff tails (8,380 extra outbox attempts),
not only broker boot time. Latency does not include later duplicate ACK completion.

The ordinary regression gate also passed: **137 tests**, zero failures/errors/
skips, **117.21 seconds**. The experiment profile additionally ran the upstream
common/Listing tests (69) and one Trade IT containing these six cases. An initial
full harness check passed before serializing sampler updates and tightening the
outage clock; only the final run above is the recorded result.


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

The harness overwrites versioned result CSV/environment files; review the diff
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
