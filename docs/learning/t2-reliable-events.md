# T2: Reliable events — interview notes

## Design and reasons

A business change and its outbox snapshot commit in the same PostgreSQL transaction.
Publisher claims ten rows with SKIP LOCKED, commits a 60-second lease, sends outside
the DB transaction, then marks SENT only for its lease owner. Unknown send outcome
means resend with the original eventId and payload. Ten failed attempts become
observable FAILED rows; replay preserves IDs.

Listing inserts inbox(eventId) and applies only a newer full snapshot in one local
transaction, then ACKs. The expiry inbox also shares the expiry transaction, but
uses exact trigger version/deadline rather than newer-snapshot semantics. Early or
busy checks roll back the inbox and RECONSUME_LATER. Its remoting consumer allows
16 retries before the broker DLQ path. A 60-second DB scan remains independent of MQ.

Entry points: [ADR-008](../adr/ADR-008-outbox.md),
[OutboxPublisher](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/OutboxPublisher.java),
[RocketOutboxSender](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/RocketOutboxSender.java),
[Listing inbox](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/TradabilityInbox.java),
[expiry inbox](../../marketplace-trade/src/main/java/com/melbournemarketplace/trade/ExpiryInbox.java),
[replay SQL](../../marketplace-trade/scripts/replay-outbox.sql).

## Alternatives and failure windows

A synchronous DB+MQ double write can lose the event or announce a rolled-back change.
Outbox moves that atomic boundary into the owning DB and accepts delayed delivery.
RocketMQ transactional messages are the studied alternative: half-message/local
transaction/checkback can reconcile publication, but require broker callbacks and
business-status lookup. They are not implemented or benchmarked here. Neither
option makes arbitrary consumer side effects exactly once.

- Before business commit: rollback removes state and outbox together.
- After commit/before send: durable PENDING rows remain.
- Broker down or send ACK lost: retry may duplicate; event identity stays stable.
- Publisher dies after send/before SENT: lease expiry permits another publisher to
  resend; old lease-owner fencing prevents stale completion.
- Consumer down: broker retains backlog; recovery depends on retention and offsets.
- Consumer fails before commit: no durable inbox/effect; retry. ACK lost after
  commit: inbox skips replay. Older snapshots cannot regress the projection.
- Unknown schema/entity or poison input: retry/FAILED/DLQ must be observable, not
  silently ACKed. No automatic infinite retry or historical-data retention claim.

## Measured evidence and limits

[M3-06](../testing/m3-06-concurrency.md) passed 137 tests in both modes, including
real-broker publication with injected producer-ACK loss and rejected-projection
recovery. Consumer-ACK loss was modelled by committed-ID replay. Its 138.12 s extended
run is an opt-in profile; ordinary verification was 116.22 s.
[Round 1 results](../experiments/t2-round1.md) report the actual local sample size,
latency percentiles, backlog and recovery window, with raw CSV: 8,400 outbox
records / 3,600 projection events across six faults, zero unprocessed projection
IDs and duplicate projection effects after recovery. Broker recovery was 34.687 s;
the publisher restart's max event latency was 60.084 s despite P99 27.972 s. These
numbers describe that local run only. The measurements distinguish
all outbox sends from the Listing projection path's processing and duplicate
business effects. Round 1 does not establish the PRD's 100,000-event acceptance scale,
production SLOs, arbitrary-failure exactly-once semantics or transactional-MQ speed.

[Round 2](../experiments/t1-t2-round2.md) reached that scale: 100,002 outbox rows (14,286
trades, 42,858 projection events consumed) plus nine faults at 1,000 trades each, three
repetitions, and a FAILED-outbox drill run once. All 31 phase runs reconciled to zero unsent
rows, missing or extra processed IDs, duplicate effects and projection regressions. It added
real broker redelivery after consumer crashes, dead-lettering after repeated ACK failure
(with a shortened 1 s retry ladder) and a replay with unchanged event IDs. Its caveats: the
single-threaded Listing consumer was the bottleneck, so end-to-end P95 of 147–161 s at scale is
queueing; repetition 2 is possibly contended; DLQ replay has no production tool; the publish
rate depends on a 25 ms poll.

In round 1, consumer-ack is re-publication of 25 committed event IDs (models the
inbox effect of a lost consumer ACK; not RocketMQ broker redelivery). The duplicate
and consumer-ack phases share this mechanism and differ only in count (600 vs 25).

## Likely questions

1. **Why at-least-once?** DB commit and broker send/ACK are separate; uncertainty
   must favour safe redelivery rather than risk losing an event.
2. **Why eventId and aggregate version?** Identity deduplicates delivery; version
   prevents stale snapshots overwriting newer state. They solve different problems.
3. **Why not hold a DB transaction while sending?** Broker latency would hold row
   locks/connections. A short claim transaction plus fenced lease bounds that cost.
4. **Why full snapshots?** A newer projection can recover despite gaps; commands
   such as expiry instead recheck exact identity/version/deadline.
5. **When is ACK safe?** After the inbox and business transaction commits, never
   merely after parsing or starting the update.
6. **What if ACK is lost?** Broker retries; committed inbox prevents another effect.
7. **What if the publisher restarts?** PENDING remains; expired SENDING leases are
   reclaimed. Event IDs do not change and consumers deduplicate any resend.
8. **What is the retry limit for?** Bound automatic retries and expose poison work;
   it is not permission to discard it. Operators inspect/replay FAILED/DLQ records.
9. **How does expiry recover from lost delivery?** Guarded timer checks plus the
   independent DB scan; both use the same authority-first transaction.
10. **What would you put on a resume?** The scale, fault list and zero-loss/duplicate
    result actually measured in round 2 (100,002 outbox rows, nine faults, 31 passing runs),
    with its conditions (local, synthetic, single consumer thread, shortened retry ladder),
    not a claim of universal exactly-once delivery or production throughput.
