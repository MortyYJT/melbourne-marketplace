# Gateway authentication

The WebFlux gateway forwards `/api/v1/auth/**` and `/api/v1/users/**` unchanged to
`USER_URL`. Offer submission POST `/api/v1/listings/*/offers` precedes the general
Listing route and forwards to `TRADE_URL`, as do `/api/v1/offers/**` and
`/api/v1/trades/**`. These routes require bearer authentication and the denylist
check. Discovery uses `lb://marketplace-trade` with the same precedence.
Default routing is static HTTP, compatible with server-lite without Nacos.
`GET /api/v1/health` remains public and aggregates the same user/listing/trade health URLs.

## Request flow

1. `CorrelationIdWebFilter` accepts `[A-Za-z0-9._-]{1,64}` or generates a UUID,
   forwards it to user, and sets one response header before commit. Reactive execution
   uses Reactor context, not servlet MDC; downstream MVC services populate their own MDC.
2. `PrivatePathsWebFilter` rejects `/internal`, `/internal/**` and
   `/.well-known/jwks.json` with 404 ProblemDetail before authentication/routing.
3. Public register/login/refresh and GET public-profile routes ignore bearer headers.
   `/users/me` is excluded from public profile matching. Health is also public.
4. Protected routes validate RS256 using keys fetched privately from user. Shared
   `JwtValidation` requires signed sub/jti/iat/exp before conversion, validates UUID
   subject/nonblank jti and uses zero clock skew. Spring cannot synthesize missing iat.
5. The reactive authentication manager checks Redis existence of `auth:deny:{jti}`.
   Denied tokens return 401 without forwarding; Redis failure fails closed with 503.
   Redis I/O uses reactive Lettuce, never a blocking Redisson call on the Netty event loop.

Error bodies use common ProblemDetail and the same request correlation ID.
Firewall-rejected paths return 400 VALIDATION_FAILED with that ID instead of an empty
response. The gateway never fetches keys through its own public routes.

Successful JWKS HTTP responses are shared for 30 seconds
(`marketplace.auth.jwks-refresh-interval`). Concurrent cache misses share one request.
Unknown kids are rejected using the cached document without one HTTP fetch per
attacker-supplied kid. A newly rotated kid may wait up to that interval before acceptance.
Failed/empty fetches are not cached: a JWKS outage returns a 503 ProblemDetail, and the
next request retries immediately after recovery. No per-kid map grows with untrusted input.

## Configuration and D-02

| Variable | Default / purpose |
| --- | --- |
| USER_URL | `http://localhost:8081`; deployed value `http://user:8081` |
| USER_JWKS_URI | `USER_URL + /.well-known/jwks.json`; private HTTP key endpoint |
| LISTING_URL / TRADE_URL | Existing aggregate-health targets; localhost ports 8082/8083 |
| REDIS_ADDRESS | `redis://localhost:6379`; deploy with `redis://redis:6379` |
| REDIS_PASSWORD | Empty unless Redis requires authentication |
| NACOS_ADDR | Used only by the opt-in discovery profile; default `127.0.0.1:8848` |

User and gateway use the same `REDIS_ADDRESS` and separate `REDIS_PASSWORD` convention
on database 0. The gateway's Lettuce factory preserves that separate password instead
of letting Spring's Redis URL property override it. Server-lite supplies this address
and gives listing/trade `USER_URL=http://user:8081` for independent JWT validation.
The gateway application owns the only route list; the deploy-only override was removed.
Keep the discovery profile off in server-lite.

Recommended start order: PostgreSQL/Redis -> user with matching keys -> gateway.
Listing/trade need the private JWKS URL but no key files. JWKS is fetched lazily:
gateway/listing/trade can start before user, but protected requests need it available
on the first key fetch; cached keys are maintained by Spring Security. JWKS connect/read
timeouts are 1s/2s. Redis connect/command timeouts are 1s/2s.

For Nacos deployments only, start user and gateway with
`SPRING_PROFILES_ACTIVE=discovery` and set `NACOS_ADDR`. This enables user registration
and gateway `lb://marketplace-user` routes. JWKS still uses a private HTTP URL, not lb://.
Discovery is disabled by default; no Nacos service is needed in server-lite.

## Verify

Docker must run for `./mvnw -B verify`. Gateway auth tests use actual Redis 7.4 on a
random port, actual RSA signatures and a local HTTP JWKS/upstream fixture. They cover
valid/expired/forged/denied/missing tokens, raw claims, public stale-bearer behavior,
correlation IDs, and private edge paths. Existing aggregate-health tests remain enabled.

With a real gateway and user running:

```sh
python3 marketplace-gateway/scripts/auth-e2e.py --base-url http://localhost:8080
```

The script creates one synthetic account, asserts the five-step auth/logout flow and
correlation round-trip, and never prints passwords or tokens. No delete-user API exists,
so use a disposable database for repeated local runs.

Servlet listing/trade resource servers validate signature/claims/expiry independently.
They intentionally do not check Redis, matching ADR-004's <=15 minute direct-network
logout window; the gateway performs revocation checks. Production denylist Redis must
preserve keys through suitable eviction/durability settings.
