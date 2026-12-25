# Listing CRUD and publication (M2-02 / M2-03)

The HTTP contract is in `docs/contracts/listing-api.yaml`. A create stores
a private DRAFT. There are no address or coordinate columns or request fields.

Set `LISTING_DB_PASSWORD`; optional `LISTING_DB_URL` and `LISTING_DB_USERNAME`
default to the local `listing_db` / `listing_svc`. Flyway creates the tables.
`USER_URL` (default `http://localhost:8081`) supplies the JWKS endpoint for local
JWT verification. Nacos is disabled by default; `discovery` opts in, matching the
gateway's discovery routes. Server-lite uses static routing and its own DB env file.

`ListingController` validates JSON/query input and extracts JWT `sub`.
`ListingService` applies ownership, visibility and state rules; `ListingMapper`
executes the SQL. Public gateway reads permit anonymous callers but validate a
supplied bearer and check Redis revocation. `/mine` and all mutations are private.
Listing verifies JWTs again, and all listing controller responses use `no-store`.
Anonymous/nonowner AVAILABLE detail uses ADR-010's Caffeine L1 (1,000 entries,
1 s maximum lifetime) and version-fenced Redis L2. Owner reads always load
PostgreSQL; hidden and RESERVED/SOLD views never populate either tier. Anonymous
missing IDs have a 250 ms L1-only negative entry. `REDIS_ADDRESS` defaults to
`redis://localhost:6380`; `REDIS_PASSWORD` is optional. Server-lite uses its existing
8 MiB `cache-redis`, separate from auth's `noeviction` Redis; memory caps are unchanged.

`ListingDetailCache` merges concurrent reads with identity-checked placeholders.
Each instance attempts asynchronous registration on `listing-detail-invalidated-v1`
after a successful L2 read initializes the lazy client. An atomic claim and a 5 s
next-attempt deadline prevent concurrent/repeated attempts; readers never wait
for listener registration. While unsubscribed, completed entries stay out of L1;
L2/DB reads continue. Subscribe/reconnect clears L1. A best-effort per-ID Redisson
lock waits at most 100 ms with a 3 s lease; a loser rechecks L2 once, then reads DB on a miss.
Losers and lock failures never begin/fill.
Redis get/begin failures also go straight to DB without put or a retry loop.

`ListingCacheStore` runs begin/fill/invalidate Lua on
`listing:public-detail:v2:{id}`. Begin stores Redis time and a fresh token. The
subsequent DB statement runs outside any caller transaction, with a 2 s query
timeout. Fill requires the same token, a nondecreasing version and less than 2 s
elapsed by Redis time. Payload expiry is jittered to 4–5 s from begin and clamped
to Redis now + 5 s; L1 inherits its remaining lifetime and never renews it.
Fences expire after 60 s; missing/evicted fences reject old fills. After commit,
metadata edits, archive, synchronous projection and inbox projection invalidate
L1 and raise the Redis floor. Equal-version invalidation still publishes to all
subscribed instances. Missed signals recover through expiry: ADR-010 conservatively
bounds cache-added staleness to 7 s from the Listing DB commit, separate from
Trade-to-Listing event lag. No cache value authorizes a write or decides tradability.

V5 adds an internal `read_version` and an incrementing BEFORE UPDATE trigger,
covering metadata and projection changes without exposing a new API field.
Existing rows begin at 1; the constant default avoids rewriting existing data on
PG17. `updatedAt` still changes only on create/edit/archive. REPLICA IDENTITY FULL
is deferred to M4-04; this migration does not enable CDC.
`TRADE_URL` defaults to `http://localhost:8083`; configure the same
`MARKETPLACE_INTERNAL_TOKEN` in Listing and Trade. The `discovery` profile uses
`http://marketplace-trade` with a load-balanced RestClient builder instead.

Create hashes the validated record, independent of JSON property order.
`CreateIdempotency.claim` commits the ADR-006 claim separately; `ListingCreation`
locks that claim and atomically inserts the listing and stores its original 201
body. A 30-second lease permits same-key recovery after a crash; a replacement
claim token prevents an old execution from writing. Completed keys expire on
reuse after 24 hours. A repeated completed create returns the original view,
even after later edits/archive.

PATCH/archive lock the listing row and perform a conditional content-version
update. Browse combines bound filters with AND and always uses createdAt/id
descending ties. Offset pages are deterministic under ties, not snapshots across
concurrent writes.

`PublicationClaims` locks that same listing row before inserting a publication claim.
`idempotency_keys.listing_id` and its partial index support the guard:
IN_PROGRESS and UNCERTAIN block edits/archive, including lease-lapsed rows.
The V2 migration adds the deterministic UUIDv5 command ID, frozen JSON payload,
response status and completion time to the same ADR-006 row. Nullable additions
let the previous create-only version keep writing during rollback. Final results
remain replayable for 24 hours after completion, even after prolonged uncertainty.
M2-04 handoff: add idempotency cleanup later, preserving unresolved authority rows.

`PublicationService` claims in a transaction, calls Trade outside any transaction,
then finalizes under the listing lock and current lease token. RestClient uses the
ADR-005 1s connect / 2s read limits and `@HttpExchange`; there is no application
retry loop. Trade 5xx/transport errors mark UNCERTAIN; only an owner's same-key
retry re-sends the frozen command. The README/error mapping in `docs/contracts`
defines final outcomes. Local draft-unpublish/version/archive errors are stored
as final keyed responses too. A newer synchronous snapshot updates the projection
without changing contentVersion; old snapshots cannot overwrite a newer projection.
M3-04 supplies the outbox/inbox event path.

With JDK 21 and Docker available, run:

```sh
mvn -q -pl marketplace-listing,marketplace-trade -am verify
```

CRUD/lease/concurrency tests use PostgreSQL 17. Publication tests use a local HTTP
Trade double for timeouts, socket failures and response mappings. The deployment bootstrap test runs
Flyway as a non-superuser role and checks database isolation. Gateway tests use
signed JWTs and Redis 7.4 in their own module. No developer database or fixed host ports are used.
Deployment provisions the listing role/database idempotently before activating
applications; the persistent first-init script is not used for this step.

`ListingCacheProtocolTests` uses real PG/Redis for stale fills, equal-version
notifications, two L1 holders, reconnect, a paused Redis concurrency regression,
subscription failure throttling, single-flight follower waiting/error propagation,
completion after invalidation and a fresh snapshot inside an outer REPEATABLE READ transaction. The pub/sub test extends
only test-entry expiry so TTL cannot make it pass. Existing cache/inbox tests
retain ownership, no-store, malformed-payload, Redis-down and rollback checks.
The bootstrap test upgrades an existing V4 row to V5 under the service role.

M4-01 verification after review and the observability merge (2026-12-03), with JDK 21: `./mvnw -B verify` completed with
BUILD SUCCESS in 2:32, **256 tests, 0 failures, 0 errors, 0 skipped** across the
reactor (75 Listing tests). Boot resolves Caffeine **3.2.4**. This is functional
verification, not a throughput or staleness experiment.
The paused-Redis regression measured 315 ms for one miss and 397 ms for ten
concurrent distinct misses in that run (assertion: less than 2× the single miss).
Before the fix, the same regression failed at 357 ms versus 3,965 ms. A separate
failed-registration test keeps L1 empty and checks one registration attempt
across five reads. Full fault/load experiments remain M4-02.

The opt-in `read-baseline` Maven profile seeds 30,000 rows in disposable containers
and records EXPLAIN plus cached/uncached detail measurements. See
`docs/benchmarks/m2-04-read-baseline.md` for results, reproduction and consistency
limits. Those committed numbers describe the historical M2-04 Redis-only path;
rerunning the profile now exercises the current L1/L2 implementation. M4-02 owns
the two-instance fault/load comparisons.
