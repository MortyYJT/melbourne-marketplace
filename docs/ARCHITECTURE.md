# Architecture for v1.0

The original services remain reproducible from `9993a57`. The target is one
Java 21 Spring Boot application with MyBatis-Plus and Flyway. Run two instances
against one PostgreSQL 17 primary for acceptance. Start from an isolated empty
database. Keep old environments, data and namespaces separate.

## Ownership

| Module | Tables and responsibility |
| --- | --- |
| app | Sole entry point, migrations, authentication context and use-case transactions |
| common | idempotency_keys, outbox, inbox, reminder_jobs |
| user | users, user_contacts, refresh_families, refresh_tokens, cancellation_events, risk_flag_periods |
| listing | listings, listing_versions, listing_version_images, photos, favorites, categories, suburbs, suburb_distances |
| trade | offers, offer_rounds, trades, trade_status_history, trade_contact_grants |
| search | search_synonyms and a read-only listing query contract |
| notification | notifications, email_deliveries |

Use public Java interfaces across modules. Keep mappers private to their owner.
Common depends on no business module. Trade uses listing and user interfaces.
App assembles the graph with one datasource and one transaction manager.

## Consistency

Use integer AUD cents, UTC instants and PostgreSQL READ COMMITTED. Acquire necessary
locks in order of receipt, listing, offers, trade, users and photos. Sort peers by ID.
A contact deletion holding a user lock must never lock a listing or trade in reverse.
Re-read state and take `clock_timestamp()` after locking. Accept only strictly before
the persisted deadline. Ordinary reads filter by time without mutating data.

Claim a keyed command with a short lease. Recheck the claim token, owner, action and
request digest. Reject a changed payload and replay a finished result safely.
Persist the business effect, history, outbox and final receipt atomically. Never
store raw contact values or tokens in a replay. Roll back all effects on unexpected
failure, including deferred constraint failures.

Use composite foreign keys for the current listing version, current offer round,
accepted participants and round, and listing-to-trade pointer. Defer circular
current pointers until commit. Enforce one waiting offer per buyer and listing,
one trade per offer, one active trade and one completed trade per listing using
unique constraints or partial indexes. Reconcile both directions of active pointers
and the latest history entry against current state.

A delayed RocketMQ check, scan and necessary write share one conditional expiry
operation. Recheck the current trade ID, state, version and deadline. Restore saved
listing time once at actual release. Accepting B while expiring A preserves the
paused balance without publishing a temporary available state. A business conflict
for B can commit A's cleanup with a failed receipt. Unexpected failures roll back both.

## Access and recovery

Nginx forwards to app replicas. Spring Security validates RS256 tokens. Use BCrypt,
in-memory browser access tokens and a path-limited HttpOnly, Secure, SameSite
refresh cookie. Access tokens last 15 minutes. Each refresh token lasts 14 days
from issuance. Serialize rotation across tabs. Lock the family before checking
the refresh token. Commit family revocation on reuse of a consumed token. At
logout revoke the family and deny the access token for its remaining lifetime. Check CSRF and origin on refresh
and logout. Reject requests that require unavailable authentication state.

Use separate Redis instances for authentication and the listing cache. Apply shared
limits through Redis and Lua, with Sentinel for local isolation. Verify live state,
time and read version even on cache hits. Authorize private object signatures and
contacts separately. Bound database fallback on cache failure. Use PostgreSQL for
bilingual search and precomputed directed suburb distances. Use a GIN index on
`listing_versions.search_vector` and restrict results to the current, live and
unexpired version. Check plans with historical versions present.

Deliver committed events through leased outbox claims. Deduplicate by consumer
and event ID, and use business uniqueness across different IDs. Revalidate timed
events and reminders. Recover expired leases, drain successive pages, revisit
busy rows, reconcile unknown mail receipts and preserve failed events for replay.
Keep operational endpoints, raw logs and backups private. See the
[contracts](contracts/README.md) and [acceptance plan](ROADMAP.md).
