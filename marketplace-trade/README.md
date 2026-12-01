# Tradability authority stub (M2-03)

The internal API follows `docs/contracts/tradable-listings-api.yaml`. Configure
`TRADE_DB_PASSWORD`; URL/user default to local `trade_db` / `trade_svc`. Flyway
creates the authority and command-result tables. Internal requests require the
same `MARKETPLACE_INTERNAL_TOKEN` as Listing, enforced by the common internal
filter. No endpoint is routed publicly by the gateway. Nacos registration is
off by default and opt-in under `discovery`, as in the other services.

`TradabilityController` validates input, then `TradabilityService` inserts the
command key, locks/changes the authority and stores the result in one PostgreSQL
transaction. Concurrent duplicates wait on the unique command ID and replay the
committed result; a rollback removes both the claim and business change. Hashes
include the concrete listing ID. Current ownership/version checks follow replay.
Real changes advance version once; ELIGIBLE/RESERVED publish is unchanged, SOLD
is terminal, and INELIGIBLE/RESERVED unpublish returns LISTING_LOCKED.

This is a small authority stub, not the M3 order workflow. RESERVED/SOLD are
tested with database fixtures; no reservation mutation endpoint is exposed.
M3-01 adds the trade/offer workflow while preserving authority and idempotency
semantics. M3-04 adds the transactional outbox; this stub emits no events yet.
After 24h command retention, a repeated old command can return VERSION_CONFLICT
instead of replay; its frozen expectedVersion prevents a second transition.

Run `mvn -q -pl marketplace-listing,marketplace-trade -am verify` with JDK 21 and
Docker. Tests cover real PostgreSQL transitions, ownership/version conflicts,
replay/mismatched keys, concurrent commands, rollback atomicity, internal auth,
and deployment provisioning as the non-superuser service role.
