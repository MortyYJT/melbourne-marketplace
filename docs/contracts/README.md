# API contracts

| File | Purpose |
| --- | --- |
| [user-api.yaml](user-api.yaml) | OpenAPI 3.1 user registration, login, refresh, logout, profiles and internal JWKS |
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
