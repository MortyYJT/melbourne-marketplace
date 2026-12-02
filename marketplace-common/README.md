# marketplace-common

A technical library for blocking Spring MVC services, with error/filter/ID helpers and
optional JWT resource-server configuration. It has no domain model, database access or
application service-client interfaces. Add a Maven dependency on
`com.melbournemarketplace:marketplace-common` using the reactor version.

## Automatic MVC setup

Spring Boot discovers `CommonAutoConfiguration` through
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
It only activates in servlet web applications. The optional MVC dependency does not bring
a servlet server into a WebFlux gateway.

Request flow:

1. `CorrelationIdFilter` reads `X-Correlation-Id`, or generates a UUID when absent or outside `[A-Za-z0-9._-]{1,64}`.
   It sets the response header and MDC `correlationId`.
2. `InternalTokenFilter` protects `/internal` and `/internal/**`, relative to the servlet
   context path. It compares UTF-8 token bytes using `MessageDigest.isEqual`. Missing or
   empty configured tokens reject every internal request.
3. The controller runs. `CommonExceptionHandler` translates business failures, body and
   request-parameter Bean Validation failures, malformed bodies, missing resources, and
   unexpected exceptions into ProblemDetail responses. Framework errors share the same
   code/correlation envelope and use safe details rather than converter messages.
   MVC lookup paths are decoded, matrix parameters stripped, and dot segments collapsed
   before checking the internal path pattern; raw URI prefix checks can be bypassed.
4. The correlation filter removes its MDC entry in a `finally` block.

For business failures, throw `new BusinessException(ErrorCode.STATE_CONFLICT, "…")`.
Details must be safe to show to clients. The contract lives in `docs/contracts/errors.md`.
Unexpected exceptions are logged once by the handler; their message and stack trace are
never sent to the client. Validation responses omit rejected values to avoid leaking secrets.

Configure each consuming MVC service's `application.yml`:

```yaml
marketplace:
  internal-token: ${MARKETPLACE_INTERNAL_TOKEN:}
logging:
  structured:
    format:
      console: ecs
```

Spring Boot 3.5 writes JSON and includes MDC fields using its built-in structured logging.
No custom encoder is needed. Provision the internal token per environment; never commit
its value. This filter supplements network isolation; the gateway must still never route
internal endpoints.

## IDs and execution boundaries

Use `Ids.newId()` for UUIDv7 identifiers (java-uuid-generator), stored as PostgreSQL
`uuid`. The shared generator supports concurrent calls. Time ordering improves index
locality; IDs are not a guarantee of global transaction order.

MDC is thread-local. The filter scopes it to synchronous servlet request execution;
background tasks and asynchronous continuations need explicit context propagation.
Incoming correlation IDs are tracing labels, never proof of identity or authorization.
The common module does not change gateway logging or security configuration.

Async MVC dispatch needs explicit MDC propagation.

## Servlet resource servers

Listing and trade add the optional OAuth2 resource-server dependency and configure
`marketplace.auth.jwk-set-uri`. `ServletResourceServerAutoConfiguration` then installs
RS256 verification from the private user JWKS endpoint and a stateless filter chain.
Health is public; internal routes still require the existing internal-token filter;
all other routes require JWT authentication. Services can supply their own
`SecurityFilterChain`/`JwtDecoder`; the defaults back off. User keeps its own policy.

`JwtValidation` shares required raw-claim checks and zero-skew validation with user and
the WebFlux gateway. Common's servlet security configuration does not activate in
reactive apps. `Problems.create` also accepts an explicit correlation ID for reactive
callers, where thread-local MDC is not the request context. JWT decoding uses lazy
private JWKS fetches with 1s connect / 2s read timeouts; startup needs no live user.

`ServletFirewallAutoConfiguration` installs Spring Security's request-rejection handler
when servlet security is present. It writes a 400 VALIDATION_FAILED ProblemDetail in
the original request/MDC scope rather than calling `sendError`, avoiding a second
`/error` dispatch with missing correlation context. Applications can override the handler.

Observability: Micrometer's OTel bridge and Prometheus registry are shared technical
plumbing. Tracing/export defaults off; `TracingEnvironment` also excludes Boot's
OTel tracing SDK configuration while disabled: no span processor/exporter is
created; Boot's pre-existing OTel log-record batch processor is unchanged.
`MessageTelemetry` scopes and restores both trace context and correlation MDC. W3C transport metadata stays outside business JSON. See
[local observability](../docs/ops/OBSERVABILITY.md) and [JFR](../docs/ops/JFR.md).
