# ADR-005 Service-to-service HTTP client

Status: accepted (2026-11-30)

Options: OpenFeign (feature-complete mode, extra annotations/proxies), Spring `RestClient` +
`@HttpExchange` interface clients (in Spring Framework 6, no extra dependency), WebClient
(reactive; services are blocking MVC).

Decision: `RestClient` + `@HttpExchange` with `@LoadBalanced` builder (Nacos discovery).
Connect timeout 1 s, read timeout 2 s by default; retries only for idempotent internal commands
(they carry a command id). Internal endpoints live under `/internal/**`, require header
`X-Internal-Token` (per-environment secret), and are never exposed by the gateway.
