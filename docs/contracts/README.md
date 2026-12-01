# API contracts

| File | Purpose |
| --- | --- |
| [user-api.yaml](user-api.yaml) | OpenAPI 3.1 user registration, login, refresh, logout, profiles and internal JWKS |
| [listing-api.yaml](listing-api.yaml) | Owned draft CRUD/archive, public browse, publish/unpublish and owner operation queries |
| [tradable-listings-api.yaml](tradable-listings-api.yaml) | Trade-owned commands, authoritative state and command-result queries; all `/internal/**` require X-Internal-Token |
| [listing-tradability-changed.schema.json](listing-tradability-changed.schema.json) | Trade outbox -> Listing inbox full-snapshot event, schema version 1 |
| [errors.md](errors.md) | Shared RFC 9457 ProblemDetail fields and stable error code/status mappings |

These contracts describe target behavior, not a claim that the endpoints are deployed.
Auth and revocation decisions come from ADR-004; keyed-idempotency scope comes from ADR-006.
The JWKS operation is marked `x-internal: true` and must be excluded from public gateway
routing even though it appears in the same source contract.

## Versioning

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

## Validation

Run from the repository root:

```sh
npx --yes @redocly/cli lint docs/contracts/user-api.yaml
```

The password schema counts characters, while BCrypt's limit counts UTF-8 bytes. Server
validation must enforce both the 8–72 character policy and the 72-byte maximum, rejecting
oversized passwords rather than truncating them.

## Decisions for lead review (M2-01 draft)

The new listing files are **proposed cross-service contracts**, not implementation approval.

The specific ADR-006 rules take precedence over the abbreviated architecture cross-cutting
summary. The following fill gaps in the PRD/ADRs and need lead approval:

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
   A query/projection alone is not an authorization to edit: confirmed INELIGIBLE plus no
   unresolved/in-flight publication is required. Open offer/trade amount snapshots never change.
   Archive is soft, allowed for DRAFT/OFFLINE/SOLD, forbidden while RESERVED or still AVAILABLE;
   retain rows for history/events, no restore/hard delete in v1. Already archived DELETE returns 204.
5. **Keyed owner operations:** extend required Idempotency-Key from create (ADR-006) to
   publish/unpublish. PATCH/DELETE use content versions/natural archive repeatability instead.
   Hash effective input plus the concrete target ID, even though the key scope uses a route
   template. Replay final business status/body, refresh only correlation transport metadata.
6. **Uncertain cross-service outcomes:** Listing durably allocates operationId before Trade I/O;
   use that UUIDv7 as the internal command key (not the external client key). Freeze the payload
   and last known Trade version; pending intents block competing writes. Return 200 only on a
   confirmed Trade result. On transport failure return 503 UPSTREAM_UNAVAILABLE with operationId,
   never fake success; the owner queries the operation resource. Same key while pending returns
   409 REQUEST_IN_PROGRESS. A recoverer uses the exact internal command/result query; no fresh ID
   or matching-current-state guess. Retain pending operations, alert stalled recovery. Keep
   completed public/Trade command records at least 24h after completion. If final evidence may
   have expired, retain PENDING and escalate rather than treating a late CAS rejection as proof
   of the original outcome. This recovery journal/API is a proposed extension, not in ADR-006's
   minimal public create replay table.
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

### State mapping, races and recovery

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
current state. An eligibility event alone does not resolve an uncertain command's exact outcome.

Trade arbitrates accept versus unpublish using the same authority row/conditional transition
(INV-01/02/04); Listing must not independently decide based on cache or public status (INV-06).
Cancellation/expiry only release the matching active trade and version; completion makes SOLD
terminal (INV-03). Those are local Trade operations, not extra internal mutation endpoints here.
Same-key replay plus inbox(eventId) and the projection version guard handle retries/reordering
(INV-05). Business state, command result and outbox commit in one Trade transaction; Listing
inbox and projection commit together and ACK follows commit. Unknown listing/schema events
retry or enter an observable quarantine; do not commit a processed inbox marker without handling
that case. Durable pending recovery covers crashes/timeouts (INV-07); metadata price edits cannot
rewrite Trade's offer/payment snapshots (INV-08). No cross-service transaction or database access.

### Contract validation

```sh
npx --yes @redocly/cli lint docs/contracts/user-api.yaml docs/contracts/listing-api.yaml docs/contracts/tradable-listings-api.yaml
npx --yes --package ajv-cli --package ajv-formats ajv compile --spec=draft2020 -c ajv-formats -s docs/contracts/listing-tradability-changed.schema.json
```

Draft review should specifically consider the eight decisions above before M2-02/M2-03 or
M3 implementation. The M2 Trade stub must implement the same authority/error/version/command
contract; it must not turn every publish/unpublish into an unconditional success.
