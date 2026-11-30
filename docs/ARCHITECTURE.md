# Architecture — Melbourne Marketplace

Status: draft v0.1 (2026-11-30). Owner of decisions: lead. Changes go through `docs/adr/`.
Source requirements: `docs/PRD.md`.

## 1. System context

```mermaid
flowchart LR
    U[Buyer / Seller<br/>browser] -->|HTTPS JSON| GW[Gateway]
    GW --> USR[User Service]
    GW --> LST[Listing Service]
    GW --> TRD[Trade Service]
    GW --> SRC[Search Service]
    LST -- "sync command (internal HTTP)" --> TRD
    TRD -- "events via Outbox + RocketMQ" --> LST
    LST -- "WAL / Debezium (M4)" --> SRC
```

Five deployable Spring Boot services. One PostgreSQL server hosts three databases
(`user_db`, `listing_db`, `trade_db`), each with its own role and Flyway migrations. No service
reads another service's database.

## 2. Service responsibilities

| Service | Owns (authoritative) | Does not own |
|---|---|---|
| gateway | routing, JWT check, access-token denylist check, rate limiting, correlation id | any business data |
| user | accounts, password hashes, refresh tokens, profiles, JWT signing key (JWKS) | listings, trades |
| listing | listing metadata, images refs, favorites, **public status projection** | whether a listing can be traded |
| trade | `tradable_listings` (tradability + active trade), offers, trades, simulated payments/refunds, notifications, messages | listing text/photos |
| search | ES index + sync checkpoints (derived, rebuildable) | anything authoritative |

## 3. The tradability protocol (core decision, ADR-002)

Trade is the single authority for "can this listing be traded right now". Listing's
`public_status` is a projection carrying the Trade-side `version`.

`trade_db.tradable_listings(listing_id PK, seller_id, status, active_trade_id, version)` with
`status ∈ {ELIGIBLE, INELIGIBLE, RESERVED, SOLD}`. `SOLD` is terminal.

| Operation | Who calls | Authoritative write in trade_db (one local transaction) |
|---|---|---|
| Publish | listing → trade `PUT /internal/v1/tradable-listings/{id}` `{sellerId, eligible:true}` | upsert; `INELIGIBLE→ELIGIBLE`; `SOLD`/`RESERVED` unchanged (409 for SOLD) |
| Unpublish | listing → trade same endpoint `{eligible:false}` | `UPDATE … SET status='INELIGIBLE' WHERE status='ELIGIBLE'`; 0 rows ⇒ 409 `LISTING_LOCKED` |
| Accept offer | seller → trade | `UPDATE … SET status='RESERVED', active_trade_id=:t, version=version+1 WHERE listing_id=:l AND status='ELIGIBLE'`; 1 row ⇒ insert trade + offer ACCEPTED + outbox; 0 rows ⇒ 409 |
| Cancel / expire | buyer, seller, timer | trade conditional transition, then `UPDATE … SET status='ELIGIBLE', active_trade_id=NULL WHERE active_trade_id=:t` |
| Complete | both confirm | trade → COMPLETED, `tradable_listings.status='SOLD'` (terminal) |

Every change bumps `version` and writes a `ListingTradabilityChanged{listingId, status, version}`
event to the trade outbox. Listing applies it only if `version > projection_version`
(idempotent, order-safe). The synchronous publish/unpublish response carries the same
`{status, version}` and is applied with the same guard (fast path); the event is the guaranteed
path. A partial unique index `trades(listing_id) WHERE status IN (active states)` is a second
line of defence for INV-01. Redis, caches and ES never decide tradability (INV-06).

## 4. Trade state machine (simplified from PRD §3.1, ADR-003)

```mermaid
stateDiagram-v2
    [*] --> RESERVED: offer accepted (sync, one tx)
    RESERVED --> PAID_SIMULATED: buyer simulates payment
    RESERVED --> CANCELLED: cancel / payment deadline passed
    PAID_SIMULATED --> COMPLETED: buyer and seller both confirm handover
    PAID_SIMULATED --> CANCELLED: cancel before both confirm (simulated refund row, same tx)
    COMPLETED --> [*]
    CANCELLED --> [*]
```

`PENDING_RESERVATION`/`FAILED` are only introduced if the T1-V2 async (Redis pre-reservation +
MQ) experiment is adopted. `HANDOVER_PENDING` and `CANCEL_PENDING` are dropped because the
simulated refund and the release happen in one local transaction (see ADR-003).

## 5. Cross-cutting

| Concern | Decision | ADR |
|---|---|---|
| Versions | Java 21, Spring Boot 3.5.x, Spring Cloud 2025.0.x, Spring Cloud Alibaba 2025.0.x — to be verified in M0 | ADR-001 |
| AuthN | User service issues RS256 access JWT (15 min) + opaque rotating refresh token (hashed in DB). Gateway and every service validate JWT via JWKS. Logout revokes refresh token and denylists access `jti` in Redis (checked at gateway) | ADR-004 |
| Service-to-service | Spring `RestClient` + `@HttpExchange` interfaces + Spring Cloud LoadBalancer (Nacos). `/internal/**` never routed by gateway; requires `X-Internal-Token`. Timeouts: connect 1 s, read 2 s; retries only for idempotent calls | ADR-005 |
| Idempotency | `Idempotency-Key` header on all mutating public endpoints; scope `(user_id, route)`; stored with request hash and response for 24 h; same key + different body ⇒ 422 | ADR-006 |
| IDs | UUIDv7 generated in application code | ADR-007 |
| Events | Transactional outbox per service, poller with `FOR UPDATE SKIP LOCKED` + lease, RocketMQ 5, consumer inbox table in the same tx as the business update | ADR-008 |
| Money / time | `bigint` AUD cents; `timestamptz` UTC; display in Australia/Melbourne | — |
| Errors | RFC 9457 `ProblemDetail` with stable `code` field (`docs/contracts/errors.md`) | — |

## 6. Deployment topology

Docker Compose with profiles: `core` (postgres, redis, nacos, rocketmq), `search`
(elasticsearch), `obs` (prometheus, grafana, otel/jaeger), `apps` (the five services + web).
Only the gateway (and web) publish host ports outside dev. Target server and its resources are
not yet known (open question for the owner).

## 7. Open items

- D07 Debezium embedded vs Debezium Server — decided at M4 PoC.
- D09 Frontend stack — decided before the demo UI task (default: Vite + React + TypeScript, thin).
- Deployment server address, size and access method — needs the owner.
