# Trade authority, offers, simulated lifecycle and expiry

The internal API follows `docs/contracts/tradable-listings-api.yaml`. Configure
`TRADE_DB_PASSWORD`; URL/user default to local `trade_db` / `trade_svc`. Internal
requests require Listing's `MARKETPLACE_INTERNAL_TOKEN`, enforced by the common
filter. Nacos remains opt-in under `discovery`.

`TradabilityController` validates input; `TradabilityService` inserts the command
key, locks/changes authority, writes a full `ListingTradabilityChanged` outbox
snapshot and stores the result in one PostgreSQL transaction. Duplicates wait on
the unique command ID and replay the committed result. Seller, expectedVersion,
then transition checks retain the M2 order. Hashes include the concrete listing ID.
Rollback removes the claim, change and event together. No-op/replayed/rejected
commands emit no event. The event ID is UUIDv7, its timestamp is authority updatedAt,
and its correlation ID comes from the request. M3-04 will publish the stored payload
unchanged; nothing publishes yet. Use RocketMQ 5's exact deliver timestamp from
payload dueAt for future expiry triggers, rather than fixed delay levels.

Real changes advance version once; ELIGIBLE/RESERVED publish is unchanged, SOLD
is terminal, and INELIGIBLE/RESERVED unpublish returns LISTING_LOCKED. After 24h
command retention, a repeated old command can return VERSION_CONFLICT instead of
replay; its frozen expectedVersion prevents a second transition.

V1 is unchanged. V2 adds offers, trades, simulated payment/refund audit records,
public idempotency claims and the ADR-008 outbox. Partial unique indexes enforce
one OPEN offer per buyer/listing and one RESERVED/PAID_SIMULATED trade per listing.
Simulation records are unique per trade; a refund references that trade's payment.
Application transactions must derive amounts from the immutable trade snapshot.
No extra generic audit table or inbox is needed: Trade consumes no events yet.
The MQ expiry consumer/inbox is documented in INBOX.md. All trade mutations lock authority before
the trade row.

Live migration: V2 is additive and does not update existing authority versions,
command receipts or backfill events. Flyway creates the new tables/indexes in one
transaction as `trade_svc`;
no manual provisioning, credentials or deploy changes are required. Old application
rollback remains schema-compatible, but cannot emit events for new changes.

## Public offers

`OfferController` exposes submit, accept, reject, withdraw and `/offers/mine` per
`trade-api.yaml`. JWT participants authorize before keyed replay. `Claims`
commits a 30-second claim; `OfferExecution` locks/checks the token and lease before
business writes and holds that lock through result completion. Same-key/hash stale
claims can be reclaimed; a fenced old worker cannot mutate business state. Final
business conflicts replay like success, with fresh correlation metadata; unexpected
failures roll back and leave the claim for same-key retry after lease expiry.
Completed receipts expire after 24 hours; unfinished claims are never cleaned up.

Submit holds authority FOR SHARE through commit. Accept locks authority, then the
OPEN offer, reserves conditionally, inserts the trade and accepts the offer in one
transaction. Its three pending outbox records are ListingTradabilityChanged,
TradeReserved and TradeExpirationCheckRequested, each with a stable UUIDv7 event
ID. Other OPEN offers stay OPEN. Duplicate buyer/listing submissions use the partial
unique index and return OFFER_ALREADY_OPEN. Reject/withdraw lock only the offer;
documented new-key repeats return unchanged snapshots. Mine scopes by JWT and role
before AND filters and uses bounded offset pagination with createdAt/id DESC.

Gateway routes POST `/listings/*/offers` to Trade before its Listing route; private
`/offers/**` and `/trades/**` also route to Trade. The existing denylist check applies.
Trade detail/history and the simulated lifecycle are implemented below.
MQ publishing is documented in OUTBOX.md. The DB expiry fallback is described below.

## Trade lifecycle

`TradeController` exposes participant-only detail/history and payment-simulation,
confirm-handover and cancel. `TradeService` checks immutable participants before
replay; only the buyer can pay. All action bodies are empty objects. Commands reuse
`Claims` and its existing ADR-006 row, scope and 30-second token/lease fencing.
`TradeExecution` holds the claim lock, then authority and trade locks, until the
state, audits, outbox snapshots and result commit together. GET/history join trade,
payment and refund in one SQL statement so each item has a coherent snapshot.

Payment samples the DB clock after locking and accepts equality with paymentDueAt;
late RESERVED payment returns PAYMENT_DEADLINE_PASSED without recording payment.
Each distinct handover confirmation advances version once. The first emits
TradeHandoverConfirmed; the second emits only TradeCompleted, makes the matching
authority SOLD, and expires other OPEN offers atomically. Submission's FOR SHARE
lock prevents completion from missing a concurrent offer insert.

Either participant can cancel before completion, including after one confirmation.
Paid cancellation inserts one full simulated refund referencing the payment,
releases only this occupation to ELIGIBLE and emits TradeCancelled plus the
authority snapshot. Amounts always come from the immutable trade. These are audit
records, with no provider call or real funds. Active occupation mismatch rolls back
with INTERNAL_ERROR. Terminal/new-key no-ops happen before occupation checks, so
repeating an old cancellation cannot release a later reservation. No-op/replay
creates no timestamp, version, simulation or event changes. An overdue reservation
stays RESERVED until explicit cancellation or the expiry transaction commits.

Run `mvn -q -pl marketplace-trade,marketplace-gateway -am verify` with JDK 21 and
Docker (or the repository's `./mvnw` equivalent). Tests cover V1-to-V2 preservation,
partial indexes, simulation uniqueness, real PostgreSQL authority transitions,
check ordering, replay/mismatched keys, concurrent commands, internal auth,
outbox snapshots/rollback and deployment provisioning as the service role.
Listing's publication tests remain unchanged. Lifecycle PG tests cover state and
role errors, deadlines, replay/fencing, concurrent pay/cancel, confirm/cancel and
double confirmation, and forced terminal outbox failure rolling back refunds,
completion, offer expiry and authority changes together.

`OfferListingRaceIT` starts the packaged Listing application on a random port with
isolated PostgreSQL/Redis and signed test JWTs. It races acceptance against real
Listing -> Trade HTTP unpublish, checks both cannot succeed and validates the
winning/losing responses. The test-scoped Listing POM dependency builds that fixture without sharing its
classes or migrations;
Failsafe passes project.version as listing.version to locate the packaged JAR;
the test fails clearly before launching Listing if that file is absent. It runs
after packaging. Process output stays under target/listing-race.log.

## Reservation expiry (M3-05a, independent of MQ)

`ExpiryScan` runs every 60 seconds by default, with the first run after 60 seconds.
Scheduling is enabled unconditionally on TradeApplication, including when MQ is
off. Each pass reads at most 100 RESERVED candidates ordered by payment_due_at/id.
The bound cutoff is sampled from the DB, so the query can use trades_payment_due's
partial index. Candidate discovery holds no row locks or outer transaction.

Each call to public `ExpiryService.expire(Trigger)` has its own transaction from
the scan. It locks authority first, then trade, using FOR UPDATE SKIP LOCKED.
Multiple instances can discover the same candidate safely: a busy lock is skipped,
and a later caller rechecks the committed state. Expiry requires RESERVED, the
exact trigger Trade version and dueAt, matching activeTradeId and DB time strictly
after paymentDueAt, sampled after locking. It atomically cancels PAYMENT_TIMEOUT,
releases to ELIGIBLE and writes full TradeCancelled and ListingTradabilityChanged
snapshots. It creates no payment/refund and keeps other OPEN offers available.
The next offer can reserve normally. No migration or deploy setting is required.

MQ integration: Trigger contains tradeId/version/dueAt from the existing payload.
EXPIRED means this call applied a timeout transition, durable when the enclosing
transaction commits; UNCHANGED means stale or already resolved. NOT_DUE and BUSY require retry/redelivery. The consumer must roll
back its inbox marker and RECONSUME_LATER for those two results, rather than ACK an
early/busy check. The method uses REQUIRED propagation so the caller's inbox and
transition can share a transaction; exceptions roll back and must be retried or
observably quarantined, never marked processed silently. Unknown IDs give NOT_FOUND.
The MQ adapter is documented in INBOX.md. A failed scan candidate is logged and does
not prevent the remaining candidates from committing; later scans retry it.

Tests configure a two-minute reservation TTL and move deadlines with the DB clock,
without waiting for real deadlines. Core tests disable automatic scans via
marketplace.trade.expiry-scan.enabled=false and invoke the real transactional
service/scan directly. A separate isolated PostgreSQL test leaves scans enabled
with MQ off and overrides marketplace.trade.expiry-scan.interval to 100ms to prove
automatic release. The production interval defaults to 60s. Verify with JDK 21 and
Docker: `./mvnw -q -pl marketplace-trade -am verify`.


## T2 round-one experiments

The long opt-in harness is `scripts/t2-round1.sh` (profile `t2-round1`); it uses
isolated Testcontainers and child JVMs, not the live stack. See
[measured results](../docs/experiments/t2-round1.md) and the
[T1](../docs/learning/t1-trade-concurrency.md) /
[T2](../docs/learning/t2-reliable-events.md) interview notes. Ordinary verify does
not run this multi-minute fault experiment.
