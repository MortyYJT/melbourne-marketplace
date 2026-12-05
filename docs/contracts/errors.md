# Error response contract

MVC services use RFC 9457 Problem Details with media type `application/problem+json`.
The standard fields are `type` (`about:blank`), `title` (HTTP reason phrase), `status`
(HTTP status number), `detail` (safe human-readable explanation), and `instance`
(request URI path, excluding the query string).

Extensions:

- `code`: stable UPPER_SNAKE_CASE error identifier. Clients should branch on this field,
  never on `detail` or a validation message.
- `correlationId`: the same value as the response `X-Correlation-Id` header.
  The request header is echoed only when it matches `[A-Za-z0-9._-]{1,64}`;
  absent or invalid values generate a UUID.
- `fieldErrors`: included for Bean Validation failures; a list of objects containing
  `field` and `message`. A field is a DTO property path or controller parameter name.
  The order is unspecified. Rejected values are never included.

Example:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed.",
  "instance": "/api/v1/users",
  "code": "VALIDATION_FAILED",
  "correlationId": "request-42",
  "fieldErrors": [
    { "field": "email", "message": "must be a well-formed email address" }
  ]
}
```

| Code | HTTP status | Meaning |
| --- | --- | --- |
| VALIDATION_FAILED | 400 | Invalid request fields, parameters, or request body |
| UNAUTHENTICATED | 401 | Authentication missing or invalid, including internal token |
| FORBIDDEN | 403 | Caller lacks permission |
| NOT_FOUND | 404 | Resource does not exist |
| METHOD_NOT_ALLOWED | 405 | HTTP method is not supported by the endpoint |
| NOT_ACCEPTABLE | 406 | Requested response media type is not supported |
| PAYLOAD_TOO_LARGE | 413 | Request body exceeds the allowed size |
| UNPROCESSABLE_CONTENT | 422 | Request content cannot be processed |
| UNSUPPORTED_MEDIA_TYPE | 415 | Request media type is not supported |
| CONFLICT | 409 | Resource conflict |
| STATE_CONFLICT | 409 | Operation incompatible with current state |
| IDEMPOTENCY_KEY_REUSED | 422 | Same key used for a different request |
| REQUEST_IN_PROGRESS | 409 | Equivalent request has an active execution claim, or a competing write is blocked by an IN_PROGRESS/UNCERTAIN authority row (including a lapsed lease) |
| VERSION_CONFLICT | 409 | Expected listing contentVersion or Trade tradability version does not match; read the newer state before creating a new intent |
| LISTING_LOCKED | 409 | Authority is not ELIGIBLE for offer submission/acceptance; Trade also rejects unpublish outside ELIGIBLE, or a reservation prevents edit/archive |
| LISTING_SOLD | 409 | Terminal SOLD prevents new offers/trades, publication or metadata editing; soft archive does not reopen tradability |
| OFFER_ALREADY_OPEN | 409 | Another OPEN offer already exists for this buyer/listing; a new idempotency key cannot bypass the business uniqueness rule |
| PAYMENT_DEADLINE_PASSED | 409 | A still-RESERVED trade is overdue by the database clock; no payment was simulated, and this error does not claim the expiry worker already cancelled it |
| PHOTO_QUOTA_EXCEEDED | 409 | The caller already has the maximum number or total size of stored photos (ADR-013); unreferenced photos are reclaimed after 24 hours |
| PHOTO_STORAGE_FULL | 507 | Global photo byte cap or free-disk floor reached (ADR-013); nothing is evicted, listings can still use the placeholder ref |
| RATE_LIMITED | 429 | Gateway IP/user/auth-route admission or a per-instance hot-listing threshold exceeded; `Retry-After` is an advisory integer number of seconds (minimum 1) |
| INTERNAL_ERROR | 500 | Unexpected server failure |
| UPSTREAM_UNAVAILABLE | 503 | Required upstream unavailable, including an uncertain publish/unpublish outcome; not proof that the command was rejected. Also: database temporarily unavailable (connection-pool or statement timeout) → 503 with an advisory `Retry-After: 1`; a keyed command may be retried with the same Idempotency-Key |

Business exceptions expose the explicitly supplied safe detail. Unexpected failures always
use `An unexpected error occurred.`; no exception class, stack trace, or internal message
is exposed. The server logs the unexpected exception once with its correlation context.
Malformed/missing bodies use VALIDATION_FAILED without `fieldErrors`; no validated DTO exists.
Return-value validation failures are server bugs and use INTERNAL_ERROR.

Internal-token rejections follow this contract even though they happen before the MVC
controller. An unconfigured or empty `marketplace.internal-token` rejects all internal
requests. This library supplies no JWT authentication or domain authorization.

Framework parameter, type conversion and binding failures use VALIDATION_FAILED with
a generic detail; converter messages and rejected parameter values are not exposed in
the detail. The instance remains the request path, so path parameters are still visible
there. Framework status failures use the matching generic error code rather than an
exception-supplied reason. Statuses without a defined generic mapping are treated as
INTERNAL_ERROR (500); business-specific codes must be raised using BusinessException.

Spring Security firewall rejections use 400 VALIDATION_FAILED with a generic detail,
the original request path as instance, and the request's correlation ID (generated when
absent). Both WebFlux gateway and servlet services write this response directly, without
an authenticated `/error` dispatch. No fieldErrors list is included for path rejection.

## Listing and tradability details (M2-01 draft)

- Content edits in AVAILABLE/archived states return STATE_CONFLICT; RESERVED edit/archive
  returns LISTING_LOCKED; SOLD edits/publication return LISTING_SOLD. Archive of SOLD is a
  local visibility change, not an authority transition. Missing/nonpublic listings use NOT_FOUND;
  nonowner mutations of hidden listings also return NOT_FOUND. FORBIDDEN applies only when
  the listing is publicly visible to that nonowner.
- Listing uses a 30-second execution lease. IN_PROGRESS with an expired lease is treated as
  UNCERTAIN: same-key retry reclaims the frozen command, while competing writes stay blocked.
  On Trade 5xx/timeout/transport failure, return UPSTREAM_UNAVAILABLE without operationId and
  release only execution ownership. A changed payload for the same public key still returns
  IDEMPOTENCY_KEY_REUSED before Trade I/O. Listing's own active-claim REQUEST_IN_PROGRESS is
  transient; the Trade-response mapping below is separate from local validation/authentication.
- The three documented internal business 409 responses include `currentState` when the authority row exists. Listing can
  apply that newer snapshot, but must not expose the internal snapshot in a public Problem.
  This extension does not turn a failed conditional write into a success.
- Replay the stored business status/body with the current request's correlation fields.
  Final completion follows the mapping below; events/projections never resolve uncertainty.
  UNCERTAIN and lease-lapsed IN_PROGRESS Listing rows are not removed by 24h cleanup; completed
  rows keep ADR-006 retention. Only the current claim may complete/release the row. No separate
  journal, operation resource or command-result query is introduced.

### Trade eligibility response to public outcome

| Trade result | Public result | Existing Listing row |
| --- | --- | --- |
| 200 | 200 confirmed result | COMPLETED |
| 409 VERSION_CONFLICT / LISTING_LOCKED / LISTING_SOLD | 409 same code | COMPLETED |
| 404 | 409 STATE_CONFLICT | COMPLETED |
| 5xx, timeout or transport failure | 503 UPSTREAM_UNAVAILABLE | UNCERTAIN; release claim |
| 401/403/422 or other unexpected 4xx | 500 INTERNAL_ERROR | COMPLETED |

Trade 200 updates the projection under its version guard and completes the row with the public
result. Documented business conflicts complete with that public code. Trade inserts its internal
idempotency row in the business transaction, so rollback/crash leaves no orphan IN_PROGRESS;
Trade REQUEST_IN_PROGRESS is not expected and maps as an unexpected 4xx if returned. Never
pass a Trade 401 through to the caller; the public 500 uses generic safe INTERNAL_ERROR detail.

Unpublish of DRAFT is a local 409 STATE_CONFLICT check for a new intent before Trade is called,
after same-key replay/reclaim and competing-row checks. A Trade 404 maps to that same code.
After Trade's 24h result retention expires, a same-key retry can complete with VERSION_CONFLICT
even if originally applied. It does not prove no prior effect: frozen expectedVersion prevents
double apply and the event converges the projection. Retain the original key/body for retry.

## Public Trade outcomes (M3-00 draft)

The protocol/transition table is in [trade-state-machine.md](trade-state-machine.md).
Private offer/trade resources use NOT_FOUND for unrelated callers and FORBIDDEN
for a known participant using the wrong role; self-offer submission is FORBIDDEN.
Authority absence is NOT_FOUND; submission/acceptance against RESERVED/INELIGIBLE
uses LISTING_LOCKED, against SOLD uses LISTING_SOLD. Current-state conflicts use
STATE_CONFLICT; there is no public expectedVersion precondition in this draft.
The internal eligibility API retains its existing VERSION_CONFLICT semantics.

| Situation | Public result | Existing ADR-006 row |
| --- | --- | --- |
| Offer submitted / reservation accepted | 201 offer / Trade snapshot | COMPLETED; retain original result and accept Location |
| Other mutation or documented unchanged repeat | 200 snapshot | COMPLETED; no-op has no new version/event/audit |
| Final business conflict | 409 OFFER_ALREADY_OPEN / STATE_CONFLICT / LISTING_LOCKED / LISTING_SOLD / PAYMENT_DEADLINE_PASSED | COMPLETED with that error; rejected business effects absent |
| Matching active same-key execution | 409 REQUEST_IN_PROGRESS | Transient; keep key/body and retry |
| Same scoped key, changed valid body or concrete target | 422 IDEMPOTENCY_KEY_REUSED | Original row is unchanged |
| Auth/authorization/validation before claim | 400/401/403/404 | No business change/keyed result |
| Unexpected failure / uncertain transport | 500 INTERNAL_ERROR / 503 UPSTREAM_UNAVAILABLE / no response | No assumed rejection; keep key/body; replay if committed, otherwise same-key lease recovery |

Public Trade claims use the existing row with a 30-second execution lease/token.
A crash before business commit rolls back effects; a lapsed claim may be reclaimed
by the same key/hash. An old execution cannot finalize a newer claim. Successful
or business-error completion and outbox commit with the business transaction;
completed results replay for 24h after completion with fresh correlation fields,
before current state/deadline checks. A replayed receipt can be historical; GET
is the current state. No separate journal, operation resource or cross-service
UNCERTAIN command is added. Internal Trade eligibility commands still insert
their key inside their business transaction, as the accepted M2 contract requires.

Late payment checks DB time after acquiring locks. PAID_SIMULATED new-key payment
is an unchanged 200 even after its historical deadline; RESERVED after the deadline
gets PAYMENT_DEADLINE_PASSED, and CANCELLED/COMPLETED payment gets STATE_CONFLICT.
No fake cancellation/refund success is returned: paid cancellation commits the
unique full simulated refund and matching release before returning CANCELLED.

Traffic governance follows [ADR-012](../adr/ADR-012-traffic-governance.md). A 429 is
`application/problem+json`, with `RATE_LIMITED` and `Retry-After`; it does not debit
other token buckets when one bucket rejects. Gateway admission runs before proxying;
Trade hot-offer rejection runs before creating an idempotency claim. A client retrying
an unchanged mutation keeps its Idempotency-Key. Limiter Redis failure is **not** a
429: admission fails open and a separate unavailable metric is counted; auth denylist
failure keeps its existing fail-closed behaviour. Authority bulkhead/breaker rejection
is 503 UPSTREAM_UNAVAILABLE and preserves Listing's frozen UNCERTAIN command.
