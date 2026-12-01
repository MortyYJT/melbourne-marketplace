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
