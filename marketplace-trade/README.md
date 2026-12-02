# Trade authority, offers and simulated lifecycle (M3-03)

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
M3-05 adds the expiry consumer/inbox. All trade mutations lock authority before
the trade row.

Live migration: V2 is additive and does not update existing authority versions,
command receipts or backfill events. Flyway creates the new tables/indexes in one
transaction as `trade_svc`;
no manual provisioning, credentials or deploy changes are required. Old application
rollback remains schema-compatible, but cannot emit events for new changes.

## Public offers

`OfferController` exposes submit, accept, reject, withdraw and `/offers/mine` per
`trade-api.yaml`. JWT participants authorize before keyed replay. `OfferClaims`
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
MQ publishing and expiry workers remain subsequent M3 tasks.

## Trade lifecycle

`TradeController` exposes participant-only detail/history and payment-simulation,
confirm-handover and cancel. `TradeService` checks immutable participants before
replay; only the buyer can pay. All action bodies are empty objects. Commands reuse
`OfferClaims` and its existing ADR-006 row, scope and 30-second token/lease fencing.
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
creates no timestamp, version, simulation or event changes. No expiry worker is
included; an overdue reservation stays RESERVED until cancellation or M3-05 expiry.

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
