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
| REQUEST_IN_PROGRESS | 409 | Equivalent request is actively being processed, or a competing write is blocked by an IN_PROGRESS/UNCERTAIN authority idempotency row |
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

## Listing and tradability details (M2-01 draft)

- Content edits in AVAILABLE/archived states return STATE_CONFLICT; RESERVED edit/archive
  returns LISTING_LOCKED; SOLD edits/publication return LISTING_SOLD. Archive of SOLD is a
  local visibility change, not an authority transition. Missing/nonpublic listings use NOT_FOUND;
  an authenticated nonowner mutation uses FORBIDDEN.
- Listing publish/unpublish transport failure/timeout returns UPSTREAM_UNAVAILABLE without
  operationId. The existing idempotency row retains its frozen command and becomes UNCERTAIN;
  release only execution ownership. Retry the same key and body, not a fresh intent. An identical
  retry may reclaim UNCERTAIN, whereas an active duplicate or competing edit/archive/authority
  command returns REQUEST_IN_PROGRESS. Different payload for the same key returns
  IDEMPOTENCY_KEY_REUSED. A transient 409 REQUEST_IN_PROGRESS is not a final business result.
- Internal 409 responses include `currentState` when the authority row exists. Listing can
  apply that newer snapshot, but must not expose the internal snapshot in a public Problem.
  This extension does not turn a failed conditional write into a success.
- Replay the stored business status/body, with the current request's correlation transport
  fields. Only a confirmed Trade result completes the existing row; events/current state do not
  clear uncertainty. Owner same-key retry is the recovery path. UNCERTAIN Listing rows are not
  removed by the 24h cleanup; completed records keep ADR-006 retention. No operation resource,
  separate journal or command-result query is introduced.
