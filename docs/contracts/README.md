# API contracts

## Marketplace v1.0

The [HTTP contract](v1/openapi.json) covers 44 operations under `/api/v1`.
The [event schema](v1/events.schema.json) defines 16 payloads. The
[HTTP examples](v1/http.examples.json) and [event examples](v1/events.examples.json)
are independent fixtures. Use the [product rules](../PRD.md) for authorization,
state transitions, deadlines and replay semantics.

Run from the repository root with Node.js 22 or later.

```sh
npm install --ignore-scripts --no-audit --no-save --package-lock=false --prefix target/contract-tools ajv@8.17.1 ajv-formats@3.0.1 yaml@2.8.1
node docs/contracts/tests/v1.cjs
```

The checks cover operation identity, idempotency headers, sample payloads and
scheduled envelope consistency. Runtime tests must independently verify access
control, database constraints and the effect of replays.

### Cutover boundary

The rebuild reuses `/api/v1` in a fresh environment. The older compatibility
policy below applies only to the service contracts at `9993a57`. Even where a
route has the same name, authorization, fields and effects may have changed.
Keep old clients, sessions, cache keys, databases, broker groups and image
paths isolated. Switch the browser and API together in any cutover rehearsal.

## Earlier service contracts at `9993a57`

Everything below records the historical build for regression comparison.

| File | Purpose |
| --- | --- |
| [user-api.yaml](user-api.yaml) | OpenAPI 3.1 user registration, login, refresh, logout, profiles and internal JWKS |
| [listing-api.yaml](listing-api.yaml) | Owned draft CRUD/archive, public browse and idempotent publish/unpublish |
| [search-api.yaml](search-api.yaml) | Optional public English full-text/filter/centroid search with 60-second PIT cursors |
| [tradable-listings-api.yaml](tradable-listings-api.yaml) | Trade-owned eligibility commands and current state; all `/internal/**` require X-Internal-Token |
| [listing-tradability-changed.schema.json](listing-tradability-changed.schema.json) | Trade outbox -> Listing inbox full-snapshot event, schema version 1 |
| [trade-api.yaml](trade-api.yaml) | M3-00 draft: private offers, reservation/trade history and simulated payment/handover/cancel |
| [trade-state-machine.md](trade-state-machine.md) | Trade/offer transition tables, acceptance transaction, idempotency mapping, expiry and race outcomes |
| [trade-lifecycle.schema.json](trade-lifecycle.schema.json) | Full Trade progress/audit snapshots, stable eventId and per-Trade version |
| [trade-expiration-check-requested.schema.json](trade-expiration-check-requested.schema.json) | Conditional delayed expiry trigger, revalidated in Trade with a DB scan fallback |
| [errors.md](errors.md) | Shared RFC 9457 ProblemDetail fields and stable error code/status mappings |

These contracts describe target behavior, not a claim that the endpoints are deployed.
Auth and revocation decisions come from ADR-004; keyed-idempotency scope comes from ADR-006.
The JWKS operation is marked `x-internal: true` and must be excluded from public gateway
routing even though it appears in the same source contract.

### Versioning

- Within `/api/v1`, make additive, backward-compatible changes only. New optional response
  fields, optional request fields, and new endpoints are examples. Clients should tolerate
  unknown response properties and unfamiliar error codes.
- Do not remove or rename fields/routes, add required request fields, narrow accepted values,
  change established field meanings or authentication rules, or remove existing enum values
  within v1. New enum values need review because clients may use exhaustive matching.
- A breaking change requires `/api/v2` and a migration note describing the differences,
  client changes, coexistence period and v1 retirement plan. Keep v1 available during the
  documented migration period.
- `info.version` records contract revisions: patch for clarifications, minor for compatible
  additions, major for a breaking API version. The well-known JWKS path is intentionally
  unversioned; preserve its verification-key schema and rotate keys using distinct `kid`
  values rather than breaking verifiers.
- Review cross-service contracts before implementation. Keep `Problem` aligned with
  `errors.md`; retain existing code/status meanings. Adding an error code requires updating
  that document too.
- Request schemas may reject unknown properties; response consumers must ignore unknown
  properties even where the current schema lists a closed view. This preserves additive
  response evolution without permitting clients to modify protected profile fields.

### Validation

Run from the repository root:

```sh
npx --yes @redocly/cli lint docs/contracts/user-api.yaml
```

The password schema counts characters, while BCrypt's limit counts UTF-8 bytes. Server
validation must enforce both the 8–72 character policy and the 72-byte maximum, rejecting
oversized passwords rather than truncating them.

### M2-01 contract decisions approved by lead (2026-12-01)

The eight decisions below are lead-approved, including revised decision 6. Independent contract
review is still required before implementation. These contracts are not a deployment claim.

The specific ADR-006 rules take precedence over the abbreviated architecture cross-cutting
summary. The following fill gaps in the PRD/ADRs with the approved P0 choices:

1. **Draft and validation policy:** create a complete, validated DRAFT, then publish separately.
   Required title 1–120, description 1–5000, lowercase category slug 1–40, condition
   NEW/LIKE_NEW/GOOD/FAIR/POOR, 1–10 distinct public image object references (max 256 each),
   suburb/area 1–100; text is nonblank. No category catalog/JSONB attributes/uploads in P0.
   Integer AUD cents and versions use the JSON exact-integer ceiling 9007199254740991,
   within Java long. That is an interoperability bound rather than an extra business price cap.
2. **Privacy and visibility:** collect/return suburb only; no exact-address, private contact or
   coordinate fields, including owner views. Coordinate/geo search is deferred to M4.
   Nonowners can read unarchived AVAILABLE/RESERVED/SOLD; default public browse is AVAILABLE.
   Owners can also read drafts, offline and archived records. This restricts structured data;
   automated detection of private information typed into free text/images is not claimed here.
   Owner-dependent HTTP responses use no-store; server-side public DTO caching remains possible.
3. **Browse defaults:** zero-based page=0, size=20 (1–100), page max 10000; category, condition,
   full-name case-insensitive suburb, inclusive price range and status filters combine with AND.
   Sort by newest or price with createdAt DESC/id DESC ties. These are offset pages, not snapshots;
   full-text, distance and cursor search are outside P0. Mine uses JWT sub and optional includeArchived.
4. **Safe edits/archive:** immutable sellerId comes from JWT sub; never accept it from public
   input. Edit only DRAFT or confirmed OFFLINE; unpublish before editing AVAILABLE. Serialize
   metadata edits, archive and authority intents in Listing with expectedContentVersion.
   Nonowner mutations return 404 for listings hidden from that caller, 403 only when publicly visible.
   A query/projection alone is not an authorization to edit: confirmed INELIGIBLE plus no
   unresolved/in-flight publication is required. Open offer/trade amount snapshots never change.
   Archive is soft, allowed for DRAFT/OFFLINE/SOLD, forbidden while RESERVED or still AVAILABLE;
   retain rows for history/events, no restore/hard delete in v1. Already archived DELETE returns 204.
5. **Keyed owner operations:** extend required Idempotency-Key from create (ADR-006) to
   publish/unpublish. PATCH/DELETE use content versions/natural archive repeatability instead.
   Hash effective input plus the concrete target ID, even though the key scope uses a route
   template. Replay final business status/body, refresh only correlation transport metadata.
6. **Uncertain cross-service outcomes:** use only the existing ADR-006 idempotency row.
   Before the first Trade call, keep its deterministic command ID, expectedVersion and payload
   frozen in that row. Derive UUIDv5 using namespace `6b983135-41db-5b88-b703-9ce75c346e63`
   and UTF-8 name `listingId:operation:publicKey` (canonical lowercase UUIDs, operation
   `publish` or `unpublish`). This is a command-ID exception to entity/event UUIDv7 generation.
   Trade replays the same ID/payload, rejects a changed payload with 422 and retains results for
   24h per ADR-006. Insert Trade's idempotency row inside the same business transaction as the
   authority change, final response and outbox, so rollback/crash leaves no orphan IN_PROGRESS.
   Listing uses a **30-second execution lease**, longer than the 2s Trade read timeout. On
   timeout, transport failure or a received Trade 5xx, return 503 and release only execution
   ownership, marking UNCERTAIN. Same-key retry reclaims the row and re-sends the frozen command,
   never a newly captured expectedVersion. Treat **lease-lapsed IN_PROGRESS exactly as UNCERTAIN**:
   only the same intent/key can reclaim it; edit/archive/competing authority writes remain blocked
   with 409 REQUEST_IN_PROGRESS. The current claim owns row completion/release; an old execution
   cannot overwrite a newer retry's result. UNCERTAIN and lease-lapsed rows are exempt from
   24h cleanup; completed rows keep ADR-006 retention. The mapping below decides final completion.
   Keep the owner key/body through 503 or Listing's local active-claim REQUEST_IN_PROGRESS.
   Events converge projections but never resolve uncertainty. No separate journal, operation
   resource or recovery API is introduced.
7. **Authority ordering:** internal command IDs are globally unique in Trade; expectedVersion
   is mandatory (0 expects no row). Reject stale commands with VERSION_CONFLICT/currentState;
   never allow an old delayed command to override newer authority facts. Current sellerId is
   immutable. Initial publish inserts ELIGIBLE/version 1; real changes increment version once.
   Preserve ARCHITECTURE section 3: publish in RESERVED returns unchanged RESERVED/200;
   unpublish in INELIGIBLE returns LISTING_LOCKED/409, not a new no-op success. Same-key replay
   still returns its original response. SOLD is terminal. activeTradeId is non-null only for RESERVED.
8. **Event transport:** propose normal RocketMQ topic `trade_listing_tradability_v1`, tag
   `ListingTradabilityChanged`, broker message keys=eventId. No FIFO transport requirement:
   the per-listing `version` orders full snapshots, maps outbox.aggregate_version and allows gaps.
   eventId is the inbox uniqueness key, not a delivery ID; retries retain it and the original
   occurredAt/correlationId/payload. New optional fields may be ignored by consumers; incompatible
   semantics require a reviewed schema/topic version migration. Producers validate this schema;
   consumers do not reject unknown additive fields solely because this current producer schema
   lists a closed object. No price or address data is carried by this event.

#### Trade eligibility response to public outcome

| Trade result | Public result | Existing Listing row |
| --- | --- | --- |
| 200 | 200 confirmed result | COMPLETED |
| 409 VERSION_CONFLICT / LISTING_LOCKED / LISTING_SOLD | 409 same code | COMPLETED |
| 404 | 409 STATE_CONFLICT | COMPLETED |
| 5xx, timeout or transport failure | 503 UPSTREAM_UNAVAILABLE | UNCERTAIN; release claim |
| 401/403/422 or other unexpected 4xx | 500 INTERNAL_ERROR | COMPLETED |

On 200, apply only a newer authority snapshot and complete the row with the stored public
result in one Listing transaction. On the three final business 409 codes, apply a supplied
newer currentState and complete with that error. Never forward Trade 401 as owner authentication
failure; unexpected Trade 4xx responses are server integration errors with safe generic detail.
Trade REQUEST_IN_PROGRESS is not an expected command response under the atomic transaction rule;
it falls under unexpected 4xx. Listing's own active-claim 409 remains transient.

For a new intent, unpublish of DRAFT is a local STATE_CONFLICT pre-check before Trade I/O;
same-key replay/reclaim and competing-row checks precede new-intent pre-checks. Trade 404 maps
to that same 409 code. After Trade's 24h result retention, the same frozen retry may end as a
final VERSION_CONFLICT even if originally applied. That conflict does not prove the original
command had no effect: expectedVersion prevents a second apply and the event repairs projection.

#### Implementation notes for M2-02 and M2-03

- **M2-02:** public listing GET and browse authenticate a supplied bearer token, including the
  gateway denylist check; otherwise treat the request as anonymous. Invalid/revoked bearers
  return 401, never anonymous fallback. `/listings/mine` must not match the public `/{id}`
  matcher; authorize that private route before public matchers. Services still verify JWTs and
  owner visibility themselves. A nonowner mutation of a hidden listing returns 404, not 403.
- **M2-03:** the existing Listing ADR-006 row needs a `listing_id` column so IN_PROGRESS,
  UNCERTAIN and lease-lapsed claims are found per listing. Store the 30-second execution lease
  in the same row; no extra journal. A lapsed lease permits only same-key reclaim, not a competing
  mutation or 24h cleanup. Trade inserts its internal idempotency row in its business transaction.

#### State mapping and races

| Trade authority | Listing public projection |
| --- | --- |
| No initialized authority | DRAFT (version 0) |
| ELIGIBLE | AVAILABLE |
| INELIGIBLE | OFFLINE |
| RESERVED | RESERVED |
| SOLD | SOLD |

Apply both synchronous snapshots and events only when Trade version > projection version;
never modify contentVersion just because a projection advances. Archive remains independently
hidden even when a newer event arrives. A replayed command result is historical, not necessarily
current state. An eligibility event never completes an UNCERTAIN idempotency row; only the
owner's same-key retry and the response mapping above do so. A crash/redeploy that leaves
IN_PROGRESS with a lapsed 30-second lease follows that same retry path, not a permanent block.

Trade arbitrates accept versus unpublish using the same authority row/conditional transition
(INV-01/02/04); Listing must not independently decide based on cache or public status (INV-06).
Cancellation/expiry only release the matching active trade and version; completion makes SOLD
terminal (INV-03). Those are local Trade operations, not extra internal mutation endpoints here.
Same-key replay plus inbox(eventId) and the projection version guard handle retries/reordering
(INV-05). Business state, command result and outbox commit in one Trade transaction; Listing
inbox and projection commit together and ACK follows commit. Unknown listing/schema events
retry or enter an observable quarantine; do not commit a processed inbox marker without handling
that case. Frozen same-key retries resolve transport uncertainty without a second business
command (INV-07); no local write can bypass an IN_PROGRESS/UNCERTAIN authority row, including
an initial DRAFT publish whose Trade commit preceded its event. Do not expire UNCERTAIN or
lease-lapsed IN_PROGRESS rows, clear them from projections, or allow another intent after lease
expiry. Trade rolls back its idempotency row with the business transaction on crash. Metadata price edits never rewrite Trade's monetary
snapshots (INV-08). No cross-service transaction or database access.

#### Contract validation

```sh
npx --yes @redocly/cli lint docs/contracts/user-api.yaml docs/contracts/listing-api.yaml docs/contracts/tradable-listings-api.yaml
npx --yes --package ajv-cli --package ajv-formats ajv compile --spec=draft2020 -c ajv-formats -s docs/contracts/listing-tradability-changed.schema.json
```

Independent review must verify the approved decisions above before M2-02/M2-03 or M3
implementation. The M2 Trade stub must implement the same authority/error/version/command
contract; it must not turn every publish/unpublish into an unconditional success.

### M3-00 — decisions approved by lead (2026-12-02)

The M3 files extend the accepted M2 authority protocol without changing it and
gate M3 implementation. ADR-003 supplies the four Trade states; the following
lead-approved decisions are implementation requirements:

1. **Offer closure:** use OPEN/ACCEPTED/REJECTED/WITHDRAWN/EXPIRED, omit the PRD's
   ACCEPT_PENDING in synchronous V0. Keep other OPEN offers during reservation,
   release and unpublish; expire them only on SOLD in the completion transaction.
   No independent offer TTL/job. Accepted offers stay ACCEPTED and keep their
   trade link even after cancellation; an amount change requires withdraw/new offer.
2. **Paid window:** no automatic post-payment handover deadline in P0. Either
   participant may cancel until completion, including after one confirmation;
   paid cancellation makes one full simulated refund. Both-confirmed completion
   wins against cancellation only through the local conditional transaction.
3. **Command preconditions/no-ops:** no public expectedVersion field; immutable
   offer amounts, current DB state/version/occupation and keyed replay suffice.
   Use the documented unchanged 200s for repeat reject/withdraw/pay/confirmation/
   cancellation with a new key; other illegal states conflict. This lets both
   concurrent participant confirmations succeed without client-version retry churn.
4. **First confirmation event:** emit TradeHandoverConfirmed for the first party;
   the completing confirmation emits only TradeCompleted. Each is a full snapshot
   at its own Trade version. Listing continues to consume only the existing
   ListingTradabilityChanged events, never lifecycle events as release commands.

Reservation TTL=30 minutes (configurable) and strict overdue predicate `< DB now`
come from PRD/ADR-003. Payment at exact equality is allowed; late payment rejects
without a simulation while the expiry worker converges to CANCELLED. These are
not new asynchronous trade states. The expiry signal is deliberately a guarded
trigger rather than a full progress snapshot; its minimal fields follow ADR-003.

#### M3 handoff and checks

All public trade routes authenticate bearer tokens and return no-store. Scope
reads by the JWT participant before filters; wrong-role participants receive 403,
unrelated readers/writers 404. Lists use BUYER/SELLER role plus bounded offset
filters, following Listing conventions. Empty filtered lists return 200.
For TRD-07 history, `/trades/mine` supplements direct trade GET; offers expose
accepted trade IDs. No extra single-offer GET, pending operation or recovery API.
Gateway must route POST `/api/v1/listings/{id}/offers` to Trade **before** its
Listing `/api/v1/listings/**` route; `/offers/**` and `/trades/**` are private too.

Schemas validate producers; consumers follow ADR-008 inbox/newer-snapshot rules
and tolerate additive fields. Lifecycle and authority versions are independent.
The complete state/transaction/expiry protocol is in trade-state-machine.md.
No HTTP/status/schema check substitutes for M3's real PostgreSQL, MQ, concurrency
and failure tests (INV-01..08).

Run from the repository root (Node/npm required; tools stay under ignored target):

```sh
npx --yes @redocly/cli lint docs/contracts/user-api.yaml docs/contracts/listing-api.yaml docs/contracts/tradable-listings-api.yaml docs/contracts/trade-api.yaml
npx --yes --package ajv-cli --package ajv-formats ajv compile --spec=draft2020 -c ajv-formats -s 'docs/contracts/*.schema.json'
npm install --prefix target/contract-tools --no-save --package-lock=false ajv@8.17.1 ajv-formats@3.0.1 yaml@2.8.1
node docs/contracts/tests/trade-cases.cjs
```

The harness checks request/view/event schemas and mutation keys/private/no-store
structure. It does not execute transactions or prove concurrency/outbox reliability;
M3-06's real PostgreSQL tests must verify the race outcomes in the state table.
