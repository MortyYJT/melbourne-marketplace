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
| LISTING_LOCKED | 409 | Trade rejects unpublish outside ELIGIBLE (including already INELIGIBLE per the authority table), or a reservation prevents edit/archive |
| LISTING_SOLD | 409 | Terminal SOLD prevents publication or metadata editing; soft archive does not reopen tradability |
| RATE_LIMITED | 429 | Request rate exceeded |
| INTERNAL_ERROR | 500 | Unexpected server failure |
| UPSTREAM_UNAVAILABLE | 503 | Required upstream unavailable, including an uncertain publish/unpublish outcome; not proof that the command was rejected |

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
