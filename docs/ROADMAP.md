# Marketplace v1.0 delivery

The [product rules](PRD.md), [architecture](ARCHITECTURE.md) and
[versioned contracts](contracts/README.md) describe the target. The baseline is
`9993a572be7377cd88afc30e5b4d7461d8fe3e2c`. Keep status and raw evidence in the
[local ledger](DEVELOPMENT_WORKFLOW.md). Every stage requires a verified commit,
a reproducible test record, independent counterexamples and a rollback note.

| Stage | Scope | Exit evidence |
| --- | --- | --- |
| 0 | Freeze the original build and test scope | Reproducible build and [migration inventory](testing/v1-baseline.md) |
| 1 | Assemble one app and one data boundary | Seven acyclic modules, common authentication context, 26 tables, repeatable empty startup, cross-module rollback and two replicas sharing one primary |
| 2 | Account, catalog, media, favorites and search | Browser publication and edit cycle, private versions, reference protection, licensed suburb coverage and bilingual paging |
| 3 | Offer, reservation, handover and risk | Three price modes, race tests, live grants, expiry, replay, rolling cancellation counts and transaction history |
| 4 | Delivery and recovery | Reconciled notifications, leased outbox, inbox, scans, cache compensation, failure injection and S01–S09 |
| 5 | Retire obsolete paths and verify release | Clean build, web, CI, images, isolated installation and restore rehearsal, no retired paths, reconciled acceptance evidence |

## Experiments

- T01 exercises all price modes through mutual completion, including changed rounds.
- T02 increases contention to 100 concurrent requests across two replicas and
  1,000 requests overall. Distinguish conflicts, replay, limits and failures.
- T03 crosses deadlines while waiting for locks, injects failed commits, replays
  old messages and reconciles simultaneous cleanup and acceptance.
- T04 sustains 300 mixed requests per second for ten minutes on two replicas.
  Within that total, target about 123 detail requests, 39 searches and five
  business writes per second. Seed scheduled expiry work separately.
  P95 limits are 200 ms for detail, 300 ms for search and 500 ms for trade writes.
  Unexpected errors must stay at or below 0.5%.
- T05 cuts MQ immediately after a scan and expires 1,000 reservations together.
  Include a locked first row and instance loss. No assisting writes.
- T06 reconciles 10,000 message inputs including duplicates, stale versions,
  disorder, early delivery and timeout. Measure 1,000 backlog items separately.
- T07 races stale cache fills against reservation, editing and withdrawal.
  Check historical images, new signatures and contact access on both replicas.
- T08 checks 25 in-app categories, 16 mail-eligible and nine excluded categories,
  batch isolation, obsolete reminders and uncertain acknowledgments.
- T09 rebuilds from an isolated empty database, restarts, rehearses rollback and
  recovery, and traces old tests and settings to their disposition.

## Asynchronous targets

| ID | Threshold | Measurement |
| --- | --- | --- |
| S01 | P95 2 s | Commit or first eligible time to broker acceptance |
| S02 | P95 5 s | Commit to authenticated recipient visibility |
| S03 | P95 30 s | Commit or fixed batch close to provider acceptance, reporting end-to-end delay separately |
| S04 | P95 5 s | Reservation deadline to release commit under normal MQ without assisting writes |
| S05 | P99 90 s | Reservation deadline to scan commit during MQ outage |
| S06 | P95 2 min | Each long deadline type to its state change commit |
| S07 | P95 2 min | Scheduled time to durable, revalidated reminder |
| S08 | 3 min maximum | Recovery at 300 QPS to all 1,000 expected effects |
| S09 | P95 30 s | First failed invalidation to removal or reliable isolation on both replicas |

Record sample counts, timeouts, unfinished work, latency distributions and failed
IDs. Never restart a clock on retry. Report test mailbox results separately from
external provider acceptance. Do not claim a real provider result from a local sink.

Require zero duplicate active trades, duplicate sales, stale releases, repeated
local effects, late confirmations, obsolete reminder triggers, expired contact
disclosures and trade rollbacks caused by delivery failures. Reconcile data in
addition to measuring latency. Include every case AC01–AC34 and decision Q01–Q79
in the final evidence record.
