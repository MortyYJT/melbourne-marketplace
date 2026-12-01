# User service

Blocking Spring MVC service for registration, authentication and profiles. Contract:
`docs/contracts/user-api.yaml`; auth decisions: ADR-004. PostgreSQL and Redis are real
startup dependencies. There is no infrastructure-free runtime mode.

## Run locally

Start the infrastructure core using its README and provision the local `.env` from
`.env.example`. The service uses `user_db` and `user_svc`, not the PostgreSQL admin role.
From the repository root:

```sh
marketplace-user/scripts/gen-dev-keys.sh
export USER_DB_PASSWORD='the value configured for user_svc'
export USER_JWT_PRIVATE_KEY="file:$PWD/marketplace-user/.local/keys/user-private.pem"
export USER_JWT_PUBLIC_KEY="file:$PWD/marketplace-user/.local/keys/user-public.pem"
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
./mvnw -B -pl marketplace-user -am package
java -jar marketplace-user/target/marketplace-user-0.1.0-SNAPSHOT.jar
```

The key script uses OpenSSL, restrictive file permissions and git-ignored files; it
refuses to replace existing keys. Supply matching PKCS#8 private and X.509 public PEM
resources in production. No signing keys are generated automatically at service startup.

Configuration:

| Variable | Meaning / default |
| --- | --- |
| USER_DB_URL | `jdbc:postgresql://localhost:5432/user_db` |
| USER_DB_USERNAME | `user_svc` |
| USER_DB_PASSWORD | Required database password |
| REDIS_ADDRESS | `redis://localhost:6379` |
| REDIS_PASSWORD | Empty for the local unauthenticated Redis |
| USER_JWT_PRIVATE_KEY / USER_JWT_PUBLIC_KEY | Required Spring resource locations, e.g. `file:...` |
| USER_JWT_KEY_ID | JWT/JWKS `kid`; default `user-key-1` |
| MARKETPLACE_INTERNAL_TOKEN | Internal-route secret; missing/empty rejects all internal requests |

Flyway runs `V1__users_and_refresh_tokens.sql` at startup. Both Flyway core and its
PostgreSQL module are runtime dependencies, along with the driver and pinned
MyBatis-Plus/Redisson versions. ECS JSON logging uses Spring Boot's built-in encoder.

Server-lite now provisions PostgreSQL/Redis and persistent signing keys through
`deploy/compose.server-lite.yaml`. See `deploy/README.md` for its private secrets layout.
The service still requires these dependencies; it has no infrastructure-free fallback.

## Entry points and transactions

- `AuthController` validates request DTOs; `AuthenticationService` hashes passwords
  with BCrypt strength 10, creates refresh families and issues tokens through `TokenIssuer`.
  Case-insensitive email uniqueness is a PostgreSQL index, and insert-on-conflict decides
  duplicate registration races. Unknown email and wrong password share one 401 message;
  a dummy BCrypt check reduces timing differences. Login lookup and BCrypt run outside
  a transaction; only refresh-family/token creation opens the login transaction.
- Refresh credentials contain 32 random bytes, returned as unpadded base64url. Only the
  SHA-256 hash is persisted. Each expires 14 days after issuance.
- Rotation and logout lock the refresh-family row. Rotation then re-reads token state.
  The locking mapper query flushes MyBatis's local cache so a competing consume is visible.
  Reusing a consumed token revokes its family. The rotation transaction explicitly commits
  BusinessException rejections so that revocation survives the 401 response.
- Logout checks that the refresh family belongs to the JWT subject, revokes it and writes
  Redis `auth:deny:{jti}` with string value `1` and the access token's remaining lifetime.
  Redis errors propagate; no successful logout is returned on a failed denylist write.
- `UserController` reads identity from the verified JWT. PATCH tracks omitted fields
  separately from explicit null, allowing defaultSuburb to be cleared while rejecting null
  displayName. Conditional SQL assignments preserve omitted fields during concurrent edits.
  Public/private response records prevent password hashes or private email from leaking.
- `AuthenticationConfiguration` configures stateless resource-server security. Authentication
  failures use the common `Problems.create` factory, also used by the servlet token filter.
  Public routes ignore bearer headers, so an expired access token cannot block refresh,
  login or public profile reads; `/users/me` and logout still require a valid JWT.
  Signature claim checks are shared through common `JwtValidation`; auth domain code
  remains in this module.

Request bodies reject unknown properties. Passwords require 8–72 Unicode characters
and at most 72 UTF-8 bytes, with no BCrypt truncation. Bean Validation emits field errors;
unexpected failures use the common safe 500 envelope and correlation ID.

## M1-03 gateway integration

- Route `/api/v1/auth/**` and `/api/v1/users/**` to this service. Public registration,
  login, refresh and GET public-profile endpoints need no access token; logout and
  `/users/me` require one. Static routing is the default; the optional `discovery`
  profile enables user registration and gateway load-balanced routes.
- Fetch verification keys privately from user `GET /.well-known/jwks.json`; never expose
  that route through the public gateway. Only public RSA parameters are returned.
- JWTs use RS256, the configured `kid`, and required `sub`, `jti`, `iat`, `exp`.
  Lifetime is exactly 900 seconds. No issuer/audience claim is added by the current contract.
  User service uses zero timestamp skew. It explicitly rejects missing iat because Spring's
  default claim converter otherwise synthesizes an absent/null iat from exp.
- Gateway must check the Redis denylist in addition to signature/expiry. StringCodec keys
  and values are ordinary UTF-8 strings; existence of `auth:deny:{jti}` means reject.
  The user service intentionally does not enforce that denylist: direct private-network
  calls can accept logged-out access tokens until their normal expiry (at most 15 minutes).
  Reuse revokes refresh credentials, not every already-issued access JWT.
- Registration returns a profile, not tokens; clients login afterwards. Serialize refresh
  attempts. A lost successful refresh response cannot be retried safely: reuse revokes the
  family. Login again to recover.
- Deployment must provide DB/Redis credentials and matching signing keys before rollout.
  A single active signing key is exposed; overlapping key rotation is not implemented.

## Verification and limits

`./mvnw -B verify` runs real PostgreSQL 17 and Redis 7.4 Testcontainers on random host
ports, independent of dev core. User-module tests require Docker and error when it is
unavailable; they do not silently skip. In contrast, the compatibility component ITs
use `disabledWithoutDocker` (and RocketMQ additionally requires the `compat-mq` profile).
Temporary signing keys are generated outside the repository. Existing common-web tests
keep a separate web-only test application so they exercise their filters without domain
infrastructure or resource-server security. The user auth tests run the real service,
security filters, Flyway migrations, mapper transactions and Redis operations together.

Coverage includes case-insensitive duplicate races, refresh races/reuse, expiry/forgery
and missing JWT claims, logout ownership/TTL, profile privacy/PATCH semantics, request
validation and public JWKS.

PostgreSQL and Redis do not share a transaction. A crash after one write can leave a
partial logout; clients receive no guarantee of success unless the endpoint returns 204.
Consumed tokens/families are retained for reuse detection; a retention cleanup policy is
future work. Production denylist Redis needs an eviction/durability policy suitable for
revocations; the memory-limited local dev cache is not a production guarantee.

M1-03 implements gateway signature/claim checks and Redis denial through reactive
Lettuce. Public routes ignore stale bearer headers at both hops. For static deployment
set gateway `USER_URL=http://user:8081` and `REDIS_ADDRESS=redis://redis:6379`; listing/trade also need
the private user URL for their shared resource-server configuration. Start DB/Redis,
then user with keys, then gateway. Nacos is disabled unless the `discovery` profile is
explicitly selected on user and gateway. See `marketplace-gateway/README.md` and its
`scripts/auth-e2e.py` for the end-to-end register/login/me/logout/rejection flow.
