# Architecture — Melbourne Marketplace

Status: current state as of main e47c06b (2026-12-03). Decisions live in [`docs/adr/`](adr/);
requirements in [`docs/PRD.md`](PRD.md); measured evidence in [`docs/REPORT.md`](REPORT.md).

## 1. What runs where

| | Public server (server-lite, https://market.mortyyjt.site) | Local only |
| --- | --- | --- |
| Edge | Existing Caddy → `web` (nginx: static pages + `/api` proxy, real client IP) → gateway | `scripts/dev-up.sh` publishes nginx on loopback |
| Services | gateway, user, listing, trade (4 JVMs) | + search (`marketplace-search`) |
| Data | PostgreSQL 17 (`user_db`, `listing_db`, `trade_db`), auth `redis`, `cache-redis`, RocketMQ 5.3.2 namesrv + broker | + Elasticsearch 8.17.4, embedded Debezium CDC (`cdc-local` profile) |
| Governance | On (`GOVERNANCE_ENABLED=true`, [ADR-012](adr/ADR-012-traffic-governance.md)) | `scripts/dev-up.sh`: on (it renders compose.server-lite.yaml); bare jar and tests: off (code default) |
| Observability | Actuator health/Prometheus endpoints on the private network only; tracing off | `scripts/obs-up.sh`: Prometheus, Grafana, Jaeger ([OBSERVABILITY.md](ops/OBSERVABILITY.md)) |

The gateway's search route is off unless `marketplace.search.enabled=true`; on the server
`/api/v1/search/**` returns 404. The Nacos discovery starter is on the gateway, user,
listing and trade classpaths, but discovery is disabled unless the `discovery` Spring profile
is active. The local core stack (`infrastructure/compose.yaml`) starts a Nacos 2.5.1 server;
server-lite and `dev-up.sh` do not use it. Services call each other by configured URL.

Server limits ([compose.server-lite.yaml](../deploy/compose.server-lite.yaml),
[deploy/README.md](../deploy/README.md), [ADR-009](adr/ADR-009-deployment.md)):

- Each JVM container is capped at 384 MiB with `-Xmx160m -XX:+UseSerialGC
  -XX:MaxMetaspaceSize=128m -Xss512k`.
- Tomcat is capped at 50 threads and each Hikari pool at 5 connections.
- PostgreSQL 128 MiB, auth Redis 32 MiB, cache Redis 16 MiB, RocketMQ namesrv 160 MiB,
  broker 384 MiB. The combined hard memory limit is 2,288 MiB on a host shared with other sites.
- Releases are built from committed snapshots (`deploy/ship.sh`) and activated with health
  checks and rollback (`deploy/deploy.sh`).

## 2. Services and data authority

```mermaid
flowchart LR
    B[Browser] -->|HTTPS| C[Caddy] --> N[nginx web] --> GW[Gateway]
    GW --> USR[User]
    GW --> LST[Listing]
    GW --> TRD[Trade]
    GW -. "search route off on server" .-> SRC[Search]
    LST -- "sync internal HTTP: publish/unpublish" --> TRD
    TRD -- "outbox → RocketMQ: tradability events" --> LST
    TRD -- "outbox → RocketMQ: delayed expiry" --> TRD
    LST -. "local only: WAL → Debezium → ES" .-> SRC
```

| Service | Authoritative for | Store | Notes |
| --- | --- | --- | --- |
| gateway (WebFlux) | nothing | auth Redis (access-token denylist reads), cache Redis (rate-limit buckets) | JWT check via JWKS, routing, admission, time budgets |
| user (MVC) | accounts, password hashes, refresh tokens, JWT signing key | `user_db`, auth Redis (denylist writes) | RS256 access JWT 15 min, rotating refresh ([ADR-004](adr/ADR-004-auth.md)) |
| listing (MVC) | listing content, owner views | `listing_db`, cache Redis (detail L2 + rebuild mutex) | public status is a **projection** of Trade's authority; Caffeine L1 + version-fenced L2 ([ADR-010](adr/ADR-010-listing-cache.md)) |
| trade (MVC) | tradability (`tradable_listings`), offers, trades, simulated payments/refunds | `trade_db` | single authority for "can this listing be traded" ([ADR-002](adr/ADR-002-tradability-authority.md)) |
| search (MVC, local) | nothing; derived index | Elasticsearch | rebuildable from PostgreSQL ([ADR-011](adr/ADR-011-search-cdc.md)) |

No service reads another service's database. Redis, caches and Elasticsearch never decide
tradability; key writes re-check PostgreSQL.

## 3. Synchronous and asynchronous paths

**Synchronous (HTTP):**
- Browser → gateway → service.
- Listing → Trade `PUT /internal/v1/tradable-listings/{id}` for publish/unpublish
  (internal token; `/internal/**` is never routed by the gateway; [ADR-005](adr/ADR-005-service-client.md)).
- The publish response carries the authority `{status, version}`, which Listing applies with
  the same version guard as the event (fast path).

**Asynchronous (transactional outbox, [ADR-008](adr/ADR-008-outbox.md)):**
- Trade writes events into its outbox in the same transaction as the authority change.
- A poller claims rows (`FOR UPDATE SKIP LOCKED` + lease) and sends them to RocketMQ.
- Listing consumes tradability snapshots through an inbox table and applies a snapshot only
  if its version is newer.
- Payment deadlines use a RocketMQ delayed message consumed by Trade itself, plus a 60 s
  database scan as a safety net.
- Listing has no outbox; it publishes nothing.

**Commands:**
- Listing create/publish/unpublish and Trade commands take an `Idempotency-Key`
  ([ADR-006](adr/ADR-006-idempotency.md)). Auth endpoints and listing PATCH keep the unkeyed
  semantics documented in their contracts.
- An uncertain Listing → Trade outcome is kept as a frozen command for same-key retry.
- IDs are UUIDv7 ([ADR-007](adr/ADR-007-ids.md)).

## 4. Trade states ([ADR-003](adr/ADR-003-trade-states.md))

```mermaid
stateDiagram-v2
    [*] --> RESERVED: offer accepted (one transaction with the authority row)
    RESERVED --> PAID_SIMULATED: buyer simulates payment
    RESERVED --> CANCELLED: cancel / payment deadline
    PAID_SIMULATED --> COMPLETED: both parties confirm handover
    PAID_SIMULATED --> CANCELLED: cancel before both confirm (simulated refund, same transaction)
    COMPLETED --> [*]
    CANCELLED --> [*]
```

The accept takes a pessimistic row lock on `tradable_listings` (`SELECT … FOR UPDATE`), then applies a
version-guarded conditional update (`ELIGIBLE → RESERVED`). A partial
unique index allows at most one active trade per listing. `SOLD` is terminal.

## 5. Cross-cutting decisions

| Concern | Current behaviour | ADR |
| --- | --- | --- |
| Versions | Java 21, Spring Boot 3.5.16, Spring Cloud 2025.0.3, Spring Cloud Alibaba 2025.0.0.0 (Sentinel 1.8.9), MyBatis-Plus 3.5.19, PostgreSQL 17, Redis 7.4, RocketMQ 5.3.2, Elasticsearch 8.17.4 (local) | [ADR-001](adr/ADR-001-version-matrix.md) |
| Admission | Gateway Redis token buckets (IP / user / auth route, fail open) and per-gateway Sentinel caps; per-instance hot-key limits for listing detail and offers | [ADR-012](adr/ADR-012-traffic-governance.md) |
| Isolation | Listing → Trade: 8-call bulkhead and a circuit breaker; failure → 503 with the frozen command kept | ADR-012 |
| Time budgets | Gateway 10 s outer, 500 ms connect / 3.5 s per route; Listing → Trade 500 ms / 1.5 s; limiter Redis 200 ms; no added HTTP retries | ADR-012 |
| Errors | RFC 9457 problem+json with a stable `code` ([contracts/errors.md](contracts/errors.md)) | — |
| Money / time | `bigint` AUD cents; `timestamptz` UTC | — |
| Deployment | single-node Compose on a shared host behind Caddy; committed-snapshot releases with rollback | [ADR-009](adr/ADR-009-deployment.md) |
| Delivery workflow | lead / developer / reviewer agents with a task ledger | [ADR-000](adr/ADR-000-agent-pipeline.md) |
