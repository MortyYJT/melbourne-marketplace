# Error response contract

MVC services use RFC 9457 Problem Details with media type `application/problem+json`.
The standard fields are `type` (`about:blank`), `title` (HTTP reason phrase), `status`
(HTTP status number), `detail` (safe human-readable explanation), and `instance`
(request URI path, excluding the query string).

Extensions:

- `code`: stable UPPER_SNAKE_CASE error identifier. Clients should branch on this field,
  never on `detail` or a validation message.
- `correlationId`: the same value as the response `X-Correlation-Id` header.
  The request header is echoed when supplied; absent/blank values generate a UUID.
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
| CONFLICT | 409 | Resource conflict |
| STATE_CONFLICT | 409 | Operation incompatible with current state |
| IDEMPOTENCY_KEY_REUSED | 422 | Same key used for a different request |
| REQUEST_IN_PROGRESS | 409 | Equivalent request is still being processed |
| RATE_LIMITED | 429 | Request rate exceeded |
| INTERNAL_ERROR | 500 | Unexpected server failure |
| UPSTREAM_UNAVAILABLE | 503 | Required upstream service unavailable |

Business exceptions expose the explicitly supplied safe detail. Unexpected failures always
use `An unexpected error occurred.`; no exception class, stack trace, or internal message
is exposed. The server logs the unexpected exception once with its correlation context.
Malformed/missing bodies use VALIDATION_FAILED without `fieldErrors`; no validated DTO exists.
Return-value validation failures are server bugs and use INTERNAL_ERROR.

Internal-token rejections follow this contract even though they happen before the MVC
controller. An unconfigured or empty `marketplace.internal-token` rejects all internal
requests. This library supplies no JWT authentication or domain authorization.
