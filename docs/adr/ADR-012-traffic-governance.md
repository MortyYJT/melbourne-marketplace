# ADR-012 Traffic governance

Status: accepted (2026-12-03, amended by lead; amendment 3 from T5, M5-02F), M5-02 / PRD T5

## Decisions

Enable with `GOVERNANCE_ENABLED` (off by default locally, on in server-lite).
Use Alibaba-BOM Sentinel 1.8.9 core + parameter-flow extension, without its Spring starter/dashboard,
for local admission, hot parameters, bulkhead and breaker.
See [Sentinel circuit-breaking rules](https://sentinelguard.io/en-us/docs/circuit-breaking.html). Do not add Resilience4j,
threads around blocking HTTP, a dashboard, or containers. Measure added startup
heap/metaspace with the same JDK21/-Xmx160m settings before retaining the libraries.

### Gateway admission

Use atomic Redis-TIME Lua token buckets on **cache-redis**, through a separate
reactive connection/template; never use auth Redis's 12 MiB noeviction space.
The latter must retain capacity for denylist writes. Cache Redis remains 8 MiB
allkeys-lru: limiter keys may be evicted/reset, so this is best-effort admission,
not a security/brute-force guarantee. Both Gateway [Lettuce connections](https://github.com/redis/lettuce/wiki/Client-Options)
use `requestQueueSize(256)` and
`disconnectedBehavior(REJECT_COMMANDS)`: subscriber deadlines alone do not bound
retained commands on a hung connection. Limiter errors still fail open; denylist
errors still fail closed. Short bucket TTLs are twice refill-to-full
(maximum 60 s); no key per raw URL. Existing auth-service protections remain.

Check the IP, identity and (for auth) auth-route buckets atomically before debit. Rates are tokens/second; one
request costs one token. A blocked bucket does not debit the others.

| Bucket | Rate / capacity | Scope |
| --- | --- | --- |
| Client IP | 60 / 120 | Across public routed API calls |
| Authenticated user | 30 / 60 | Across routes; anonymous fallback IP 15 / 30 |
| Identity + auth route | register 0.1 / 3; login 0.2 / 5; refresh 1 / 5 | Additional bucket on auth routes |
| Identity + upload | 0.5 / 12 | Additional bucket on `POST /api/v1/photos` (amendment 4, ADR-013) |

Use authenticated JWT sub; otherwise socket IP. The server chain is Caddy ->
nginx -> gateway. Nginx trusts only the external edge network CIDR through its
[real_ip module](https://nginx.org/en/docs/http/ngx_http_realip_module.html)
(`set_real_ip_from`, `real_ip_header X-Forwarded-For`) and forwards
`X-Forwarded-For $remote_addr` as one value. Deployment derives EDGE_CIDR from
Docker's EDGE_NETWORK IPAM subnet, validates it as an IPv4 CIDR, and fails on
invalid values. Compose requires a nonempty EDGE_CIDR (`:?`); there is no fallback.
Do not guess or trust every private network.
`TRUST_PROXY=true` only on the private gateway consumes that single value;
false by default, so direct callers cannot spoof identity with that header.
Health/metrics/disabled search remain outside routed API limiting. Authentication
and denylist validation still run; login/register/refresh still ignore stale bearer.

Add per-gateway Sentinel QPS safety caps auth=20, reads=200, writes=50, and upload=30 for
`POST /api/v1/photos` (amendment 4: uploads are their own tier and no longer count as writes). These
remain local when Redis keys evict/reset; no global category buckets are needed
for the single deployed gateway. Limiter Redis errors/timeouts fail **open for
all routes, including auth**; after a failure the gateway skips limiter Redis for
1 s, then lets a single request re-probe it (amendment 3). An evictable best-effort limiter cannot justify a
new login outage dependency; the local auth cap remains. Never call Redis failure
a 429. Count rejected and unavailable outcomes separately, with bounded route-tier
labels and no user/IP/listing IDs in metric labels.

429 uses the existing RATE_LIMITED problem+json body and integer Retry-After
seconds (ceil of the largest token deficit / refill rate, minimum 1). Local
admission/hot-key rejection uses 1 s. No idempotency claim is created for a hot-key
rejection before an offer command. Retry-After is advisory, not a reservation.

### Hot keys and authority isolation

Sentinel parameter index 0 is listing UUID: Listing public detail=40 reads/s/ID;
Trade offer submit=5 submissions/s/ID. Thresholds are **per service instance**, not
a fleet/global quota. Cache hits count too. No global per-listing Redis lock/rate
protocol is added; gateway Redis limits IPs/identities/auth routes, not listing IDs.

Listing->Trade uses one Sentinel resource around the actual authority HTTP call:
8 concurrent calls, no queue. Open for 5 s after >=5 samples/10 s with >=50%
failures; allow the normal half-open probe. There is no slow-call rule (amendment 3).
Sentinel uses a strict ratio comparison; `Math.nextDown(0.5)` implements the
approved inclusive 50% boundary.
Business 4xx responses are not breaker failures. 5xx/transport errors are failures.
Blocked/open calls map to existing 503 UPSTREAM_UNAVAILABLE, retaining the frozen
ADR-006 command and UNCERTAIN retry semantics. No success fallback or projection
inference. Reads/browse do not enter this resource.

### Synchronous budgets and retries

| Call | Connect | Read/response | Total budget / behaviour |
| --- | ---: | ---: | --- |
| nginx -> gateway | 2 s | 12 s | Allows the gateway's outer deadline to complete |
| External gateway API request | — | — | 10 s including security/admission/proxy; 503 on budget exhaustion |
| Gateway -> user/listing/trade | 500 ms | 3.5 s | <=4 s; transport/timeouts ->503 |
| Gateway -> JWKS | existing 1 s | existing 2 s | <=3 s; auth failure behaviour unchanged |
| Gateway -> denylist Redis | existing 1 s | existing 2 s | <=3 s; remains fail-closed |
| Gateway -> limiter Redis | 100 ms | 150 ms | 200 ms reactor deadline; fail-open admission |
| Listing -> Trade authority | 500 ms | 1.5 s | <=2 s network budget; no DB transaction spans HTTP |
| Services -> JWKS | 1 s | 2 s | <=3 s; JWT rejection/unavailability stays explicit |
| Gateway health probes | 250 ms | 750 ms | Existing 1 s total, parallel; failed probe DOWN |
| Optional search | 250 ms | 750 ms | Existing 1 s total; enabled/down=503, undeployed=404 |
| Local search -> ES | existing 1 s | existing 2 s | One configured ES node; read-only search, independent of trades; the gateway's 1 s search deadline can win first |

Nested maxima fit the 10 s outer budget (cold JWKS <=3 s + denylist <=3 s +
limiter <=0.2 s + proxy <=4 s can consume the boundary; the outer deadline wins).
No HTTP retries are added, including client-library automatic reconnect retries.
Any future retry belongs to one calling layer, bounded by its remaining budget,
for idempotent or idempotency-keyed requests only. Existing outbox retries remain
asynchronous with their original event IDs; owner retries reuse the same key.

Cache Redis failure retains SQL fallback and its existing limits. A servlet
service that cannot acquire a pooled DB connection answers 503 UPSTREAM_UNAVAILABLE
with `Retry-After: 1` and one warning line (amendment 3). Trade failure
rejects authority writes with 503 while Listing reads/browse remain usable.
Search stays optional and independent of existing trades. No memory cap increase;
no shared-server experiment. New deployment changes are flags/addresses only.

Disable Sentinel metric file flushes (`csp.sentinel.metric.flush.interval=0`).
Send record logs to the console; block logs and EagleEye self logs still use files
in 1.8.9. Bound both log roots (`csp.sentinel.log.dir` and `JM.LOG.PATH`) to a 1 MiB
`/run/sentinel` tmpfs in each Gateway/Listing/Trade container, within existing caps.
Micrometer remains the source of operational counters; these diagnostic files are disposable.

## Decisions for lead review

All four decisions, including amendments 1–2 above, are accepted by lead.

1. Use cache-redis with short TTL/best-effort eviction semantics and fail-open
   admission for all routes; local Sentinel category caps replace global Redis
   category buckets, and denylist memory remains isolated.
2. Adopt the IP/user/auth-route rates and 429/Retry-After contract; fix nginx real
   IP handling for Caddy -> nginx -> gateway, trusting only the edge network CIDR
   and forwarding one real client IP to the private trusted-proxy gateway.
3. Retain Sentinel alone for per-instance hot keys and authority bulkhead/breaker;
   local hot thresholds are not global limits and never replace DB authority.
4. Adopt the timeout table/10 s outer deadline and no new HTTP retry layers;
   retain the frozen authority command/503 mapping under rejection or failure.

## Amendment 3 (M5-02F, from the T5 measurements)

Evidence: [T5 report](../experiments/t5-governance.md) §2 and §6.

- **Breaker: failures only.** The slow-call rule (>=50% of calls slower than 1 s) is
  removed. With Trade answering successfully in 1.2 s, inside the 1.5 s read timeout,
  it opened the breaker and cut publish success to 14–19% while Listing Tomcat was at
  18 of 50 threads. A Trade that hangs is still covered: the 1.5 s read timeout turns
  each call into a transport error, which the error-ratio rule counts (the 2 s case
  opened the breaker in T5 and in `ListingGovernanceTests`). Threads held by slow
  successes are already bounded by the 8-call bulkhead. A slow-call threshold aligned
  with the read timeout would never fire on a success, so removing the rule is the
  simpler equivalent. `marketplace.governance.breaker-slow-ms` no longer exists.
- **Limiter short-circuit.** A hung limiter Redis failed open correctly but added the
  200 ms deadline to every gateway call (a four-call trade flow reached 888 ms P99).
  After any limiter error or timeout, each gateway instance admits without Redis for
  1 s. When the window ends, only the request that wins a compare-and-set on the
  window deadline probes Redis, with the 200 ms deadline as its slot; concurrent
  requests keep skipping. A failed probe re-arms the 1 s window; any success ends the
  degraded state. Calls already in flight when Redis hangs each still pay up to 200 ms
  once; the one-probe-per-window behaviour applies after the first failure. A probe whose
  caller disconnects never completes, but its slot still expires after 200 ms. Skipped
  admissions count in the existing
  `marketplace.limiter.unavailable` metric. State is one `AtomicLong` and one flag per
  gateway; no new library. The first version re-probed with every request that arrived
  when the window ended: 15.3% of single-call operations exceeded 150 ms in the
  hung-limiter run ([re-measure](../experiments/m5-02f-remeasure.md) §3). The
  single-probe version is test-verified, not load-measured.
- **DB unavailable is 503.** Under a table lock, today's production config (30 s pool
  wait) already returned 500 INTERNAL_ERROR with a full stack trace per request. The
  failures arrive wrapped, so Spring's type match lands in the catch-all: mapper calls as
  `MyBatisSystemException` -> `PersistenceException` -> `CannotGetJdbcConnectionException`
  -> `SQLTransientConnectionException`; `@Transactional` commands as
  `CannotCreateTransactionException` -> `SQLTransientConnectionException`; and
  `ListingMapper.find` (2 s statement timeout) as `QueryTimeoutException`. The common
  servlet handler walks the cause chain and maps `SQLTransientConnectionException` or
  `QueryTimeoutException` to 503 UPSTREAM_UNAVAILABLE, `Retry-After: 1`, one WARN line.
  The pool's acquire timeout itself is unchanged (T5 §5 measured shorter values as worse).
