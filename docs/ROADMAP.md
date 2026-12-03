# Roadmap

Milestones follow PRD §8. Tasks are detailed one milestone ahead; later milestones stay at
feature level until their contracts are reviewed. Live state is in the task ledger
(`tb list`); this file is the plan.

MVP definition (for owner acceptance): M0–M3 complete (full P0 trade loop, reliable events,
T1/T2 correctness + first fault experiments) + thin web demo + one-command start. M4/M5 (T3–T5)
follow as v1.1 and are required for the full resume set.

## Critical path

```
TASK-000 pipeline ─┐
M0-01 skeleton ────┼─> M0-03 compat spike ─> M0-04 common lib ─> M1-02 user ─> M1-03 gateway auth
M0-02 compose ─────┘                                              │
                                                                  ├─> M2 listing ─┐
                                                                  └─> M3 trade ───┴─> M3 E2E ─> demo UI ─> MVP
```

## D — Public deployment (priority: owner needs a public URL from 2026-12-01)
- D-01 Landing + skeleton online: static project page (what it is, architecture diagram,
  tech decisions, live status of each milestone, GitHub link) served by the web container;
  gateway `/api/v1/health`. `server-lite` compose + deploy script per ADR-009. Depends: M0-01.
- D-02 Redeploy after each milestone merges (user auth after M1, listings after M2, trade loop
  after M3).

## M0 — Engineering skeleton

### M0-01 Toolchain + Maven multi-module skeleton
- Goal: JDK 21 (Temurin, user-local install under `~/.local/jdks`, no sudo), Maven Wrapper,
  parent POM with dependencyManagement (Boot/Cloud/Alibaba BOMs per ADR-001 candidates) and
  pluginManagement; modules `marketplace-common`, `-gateway`, `-user`, `-listing`, `-trade`,
  `-search`, each a runnable Boot app with Actuator health and a context-load test.
  GitHub Actions workflow running `./mvnw -B verify`.
- Non-goals: business code, Nacos registration (M0-03).
- Allowed paths: `pom.xml`, `mvnw*`, `.mvn/`, `marketplace-*/`, `.github/`, `README.md`.
- Acceptance: `./mvnw -B verify` green; each app starts with `java -jar` and `/actuator/health`
  returns UP (no external deps required at this stage).

### M0-02 Local infrastructure (Compose profiles)
- Goal: `infrastructure/compose.yaml` with profiles `core` (postgres 17 with init script creating
  `user_db`, `listing_db`, `trade_db` + one role each, `wal_level=logical`; redis 7.4; nacos
  standalone; rocketmq namesrv + broker 5.3), `search` (elasticsearch 8.x single node),
  `obs` (prometheus, grafana, jaeger). Healthchecks on all. `.env.example`, `make`-free
  `infrastructure/scripts/up.sh|down.sh`.
- Allowed paths: `infrastructure/`, `.env.example`, README section.
- Acceptance: `docker compose --profile core up -d` → all healthy within 3 min on this Mac;
  `psql` can log into each DB with its own role and cannot connect to the others.

### M0-03 Compatibility spike (finalises ADR-001)
- Goal: prove the version matrix with real components (Testcontainers where possible):
  MyBatis-Plus + Flyway on PostgreSQL; RocketMQ produce/consume + delayed message; Redisson
  lock; Nacos registration of user/listing services; gateway routes `/api/v1/users/**` to user
  via `lb://`. Record exact versions and test output in ADR-001.
- Depends: M0-01, M0-02.
- Acceptance: the spike tests pass in `./mvnw verify` (Nacos/gateway smoke may be a script
  against the compose stack); ADR-001 status → accepted.

### M0-04 Common technical library
- Goal: `marketplace-common` with: ProblemDetail error model + stable error codes
  (`docs/contracts/errors.md`), global exception handler auto-config, correlation-id filter
  (`X-Correlation-Id`, MDC), JSON structured logging config, UUIDv7 generator, internal-token
  filter for `/internal/**`. No domain classes.
- Depends: M0-01.
- Acceptance: unit tests for each component; one service uses it end-to-end in a slice test.

## M1 — User service + auth
- M1-01 Contracts: `docs/contracts/user-api.yaml` (OpenAPI 3.1) for register, login, refresh,
  logout, `GET/PATCH /users/me`, JWKS. (lead review before M1-02)
- M1-02 User service implementation per ADR-004 (Flyway schema, BCrypt, RS256 JWT, refresh
  rotation + reuse detection, logout denylist). Testcontainers tests incl. expired/forged token,
  duplicate email, rotated-token reuse.
- M1-03 Gateway: routes, JWT validation, denylist check, correlation id, `/internal/**` blocked;
  services as resource servers (shared auto-config in common). E2E script: register → login →
  me → logout → me rejected.

## M2 — Listing service
- M2-01 Contracts: listing API + `tradable-listings` internal API + `ListingTradabilityChanged`
  event schema (lead writes/reviews — cross-service).
- M2-02 Listing CRUD, ownership, validation, pagination, public view rules (no exact address).
- M2-03 Publish/unpublish via Trade internal API (Trade stub endpoint in trade module behind
  the real contract; replaced in M3).
- M2-04 Read path baseline: Redis cache-aside for detail + SQL/EXPLAIN baseline recorded
  (T3 group A/B).

## M3 — Trade loop (T1 + T2 correctness)
- M3-01 Trade schema + tradable_listings protocol (publish/unpublish real impl).
- M3-02 Offers: submit/accept/reject/withdraw with idempotency (ADR-006) and conditional
  reservation; partial unique index.
- M3-03 Payment simulation, handover confirmation, cancellation with simulated refund.
- M3-04 Outbox publisher + RocketMQ + Listing inbox consumer (ADR-008).
- M3-05 Expiry: delayed message + DB scan fallback.
- M3-06 Concurrency test suite: every race in PRD §3.4 asserting INV-01..08 on DB state.
- M3-07 Fault experiments T2 (first round) + learning docs T1/T2.
- M3-08 Web demo (thin) + one-command start + E2E script.

## M4 — Search & cache (T3, T4)
Status: MVP (M0–M3) is complete and live. M4/M5 are v1.1. Heavy infrastructure
(Elasticsearch, Debezium) runs locally for experiments; the shared server keeps the
lightweight stack unless memory measurements allow more (PRD D10/D11).
- M4-00 Design gate: ADR-010 L1/L2 cache invalidation protocol and acceptable staleness (PRD D06);
  ADR-011 search read model, Debezium mode/offset storage, ES version, rebuild/alias flow (D07).
  Short PoCs where a decision depends on behaviour.
- M4-01 T3 implementation: Caffeine L1 + versioned Redis L2 for listing detail, version/generation
  checks against stale backfill, invalidation reaching every Listing instance, hot-key rebuild.
- M4-02 T3 experiments: two Listing instances, uniform and Zipf loads, groups A–E, fault injection
  (backfill races, invalidation loss, avalanche, Redis down); report + learning doc.
- M4-03 Search service: ES mapping, query API (SRC-01..04: full text, filters, geo by suburb
  centroid, stable sort + PIT/search_after), PostgreSQL full-text baseline for comparison.
- M4-04 CDC sync: Debezium → versioned search snapshots → ES Bulk with partial-failure retry,
  tombstones, full rebuild with watermark + alias switch, reconciliation.
- M4-05 T4 experiments: 10k/100k (1M if resources allow) PG vs ES, CDC faults; report + learning doc.

## M5 — Governance & benchmarks (T5, full reports)
- M5-01 Observability base: OpenTelemetry traces, Micrometer metrics, structured logs, JFR recipe.
- M5-02 Traffic governance: gateway rate limiting (Redis token bucket), Sentinel hot-key limits,
  timeouts/time budgets, bounded retries, bulkheads, circuit breakers, degradation paths.
- M5-03 T5 experiments: mixed load baseline, hot key, slow downstream, service down, pool
  saturation, Redis down; one Trace/JFR/EXPLAIN bottleneck case; platform vs virtual threads.
- M5-04 T1 benchmark round (10k competing requests, ≥2 Trade instances) and T2 round 2 (larger
  scale, real broker redelivery, FAILED/DLQ replay).
- M5-05 Final reports and resume evidence: per-topic reports, architecture overview, 4–5
  evidence-backed resume bullets drafted for the owner's review.

## M6 — Product front end (after M5)
Owner decision 2026-12-03: the public URL must work as a normal marketplace page. Plain
HTML/CSS/ES modules, no framework or build step (about six views; nginx serves static files).
Focus: colour, motion and layout.
- M6-01 Front-end product pass: the marketplace is the home page (project page moves to
  `/about` with current status); split `demo.js` into per-view modules; design tokens, layout
  and motion (respecting `prefers-reduced-motion`); plain-language copy (no internal IDs,
  category keys or projection wording); silent token refresh; trade status refresh; mobile
  layout; labelled sample listings and removal of test leftovers.
- M6-02 Listing photos: upload, size/type limits and storage on the server (design first;
  memory and disk budget on the shared host).
