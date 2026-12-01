# Trade authority and schema (M3-01)

The internal API follows `docs/contracts/tradable-listings-api.yaml`. Configure
`TRADE_DB_PASSWORD`; URL/user default to local `trade_db` / `trade_svc`. Internal
requests require Listing's `MARKETPLACE_INTERNAL_TOKEN`, enforced by the common
filter. No endpoint is routed publicly. Nacos remains opt-in under `discovery`.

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
M3-05 adds the expiry consumer/inbox. M3-02/03 implement public commands on this
schema, always locking authority before trade (including payment/confirmations).

Live migration: V2 is additive and does not update existing authority versions,
command receipts or backfill events. Old RESERVED rows may reference a stub-era
trade ID without a trade record; no active_trade_id foreign key or fabricated
trade is introduced. Investigate such legacy rows before using public reservation
flows. Flyway creates the new tables/indexes in one transaction as `trade_svc`;
no manual provisioning, credentials or deploy changes are required. Old application
rollback remains schema-compatible, but cannot emit events for new changes.

Run `mvn -q -pl marketplace-trade,marketplace-listing -am verify` with JDK 21 and
Docker (or the repository's `./mvnw` equivalent). Tests cover V1-to-V2 preservation,
partial indexes, simulation uniqueness, real PostgreSQL authority transitions,
check ordering, replay/mismatched keys, concurrent commands, internal auth,
outbox snapshots/rollback and deployment provisioning as the service role.
Listing's publication tests remain unchanged.
