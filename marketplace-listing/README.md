# Listing CRUD (M2-02)

The HTTP contract is in `docs/contracts/listing-api.yaml`. Publish/unpublish and
Trade projection events are implemented by M2-03, not this change. A create stores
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

M2-03 must lock the same listing row before inserting a publication claim.
`idempotency_keys.listing_id` and its partial index support the existing guard:
IN_PROGRESS and UNCERTAIN block edits/archive, including lease-lapsed rows.
M2-03 adds its frozen command fields/result statuses in a later migration; it
must preserve the create route's stored 201 response and claim-token fencing.
M2-03/M2-04 handoff: add idempotency cleanup later, preserving unresolved authority rows.

With JDK 21 and Docker available, run:

```sh
mvn -q -pl marketplace-listing,marketplace-gateway -am verify
```

CRUD/lease/concurrency tests use PostgreSQL 17. The deployment bootstrap test runs
Flyway as a non-superuser role and checks database isolation. Gateway tests use
signed JWTs and Redis 7.4. No developer database or fixed host ports are used.
Deployment provisions the listing role/database idempotently before activating
applications; the persistent first-init script is not used for this step.
