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
Anonymous/nonowner AVAILABLE detail uses a five-second Redis cache-aside entry.
Owner reads always load PostgreSQL; hidden and RESERVED/SOLD views never populate
this cache. `REDIS_ADDRESS` defaults to `redis://localhost:6380` for a dedicated
local cache; `REDIS_PASSWORD` is optional for a separately configured Redis.
Server-lite uses its private `cache-redis`, separate from auth's `noeviction`
Redis. Redisson initializes lazily; a failed cache get goes straight to DB and
skips the put, without a circuit breaker.
Committed edits/archive and newer projections evict; Listing metadata `updatedAt`
changes only on create/edit/archive, not on Trade projection changes.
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
M3-04 supplies the outbox/inbox event path; this milestone has no event consumer.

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

The opt-in `read-baseline` Maven profile seeds 30,000 rows in disposable containers
and records EXPLAIN plus cached/uncached detail measurements. See
`docs/benchmarks/m2-04-read-baseline.md` for results, reproduction and consistency
limits. No cache value is used to authorize a write or decide tradability.
