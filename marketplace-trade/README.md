# Trade authority and offers (M3-02)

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
M3-05 adds the expiry consumer/inbox. Future payment/confirmation commands must
also lock authority before trade.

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
Only offer endpoints are implemented here: trade GET/payment/confirmation/cancel,
MQ publishing and expiry workers remain subsequent M3 tasks.

Run `mvn -q -pl marketplace-trade,marketplace-gateway,marketplace-listing -am verify` with JDK 21 and
Docker (or the repository's `./mvnw` equivalent). Tests cover V1-to-V2 preservation,
partial indexes, simulation uniqueness, real PostgreSQL authority transitions,
check ordering, replay/mismatched keys, concurrent commands, internal auth,
outbox snapshots/rollback and deployment provisioning as the service role.
Listing's publication tests remain unchanged.

`OfferListingRaceIT` starts the packaged Listing application on a random port with
isolated PostgreSQL/Redis and signed test JWTs. It races acceptance against real
Listing -> Trade HTTP unpublish, checks both cannot succeed and validates the
winning/losing responses. The test-scoped Listing POM dependency builds that fixture without sharing its
classes or migrations;
Failsafe runs it after packaging. Process output stays under target/listing-race.log.
